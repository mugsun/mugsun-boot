package com.mugsun.boot.auth;

import cn.hutool.core.codec.Base32;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import com.mugsun.boot.auth.entity.SysUserMfa;
import com.mugsun.boot.auth.mapper.SysUserMfaMapper;
import com.mugsun.boot.security.spi.ComplianceTotpProbe;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * RFC 6238 TOTP 双因子认证服务（HMAC-SHA1，6 位，30 秒步长，容差 ±1 步长）：
 * <ul>
 *   <li>支持标准 {@code otpauth://totp/...} URI（兼容 Google Authenticator / FreeOTP / 1Password）；</li>
 *   <li>Redis 原子防重放键 {@code mugsun:totp:used:<uid>:<step>}（90s TTL），同一 30 秒窗口验证码仅可消费一次；</li>
 *   <li>启用时签发 10 组 Argon2id 哈希存库的一次性恢复码（{@code XXXX-XXXX}），核销即原子烧毁。</li>
 * </ul>
 */
@Service
public class TotpService implements ComplianceTotpProbe {

	@Override
	public boolean isTotpActive() {
		return true;
	}

	public static final String MFA_TYPE_TOTP = "totp";
	/** Redis 重放防重键前缀：mugsun:totp:used:<uid>:<step> */
	public static final String REPLAY_KEY_PREFIX = "mugsun:totp:used:";
	public static final long PERIOD_SECONDS = 30L;
	public static final int CODE_DIGITS = 6;
	public static final int ALLOWED_DRIFT_STEPS = 1;
	public static final int RECOVERY_CODE_COUNT = 10;
	private static final String HMAC_ALGORITHM = "HmacSHA1";
	private static final int CODE_MODULUS = 1_000_000;
	private static final Duration REPLAY_TTL = Duration.ofSeconds(PERIOD_SECONDS * (ALLOWED_DRIFT_STEPS * 2 + 1));

	private static final char[] RECOVERY_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray();
	private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {
	};

	private final SysUserMfaMapper mfaMapper;
	private final StringRedisTemplate redis;
	private final PasswordEncoder passwordEncoder;
	private final ObjectMapper objectMapper;
	private final Clock clock;
	private final SecureRandom random = new SecureRandom();

	@Value("${mugsun.auth.totp.issuer:Mugsun}")
	private String issuer = "Mugsun";

	@Autowired
	public TotpService(SysUserMfaMapper mfaMapper, StringRedisTemplate redis,
					   PasswordEncoder passwordEncoder, ObjectMapper objectMapper) {
		this(mfaMapper, redis, passwordEncoder, objectMapper, Clock.systemUTC());
	}

	TotpService(SysUserMfaMapper mfaMapper, StringRedisTemplate redis,
				PasswordEncoder passwordEncoder, ObjectMapper objectMapper, Clock clock) {
		this.mfaMapper = mfaMapper;
		this.redis = redis;
		this.passwordEncoder = passwordEncoder;
		this.objectMapper = objectMapper;
		this.clock = clock == null ? Clock.systemUTC() : clock;
	}

	/** 当前用户是否已启用 TOTP */
	public boolean isTotpEnabled(Long userId) {
		if (userId == null) {
			return false;
		}
		SysUserMfa row = findByUser(userId);
		return row != null && Integer.valueOf(1).equals(row.getEnabled());
	}

	/** 查询当前用户 TOTP 状态与剩余可用恢复码数量 */
	public Map<String, Object> status(Long userId) {
		SysUserMfa row = findByUser(userId);
		boolean enabled = row != null && Integer.valueOf(1).equals(row.getEnabled());
		int remainingRecovery = enabled ? readRecoveryHashes(row).size() : 0;
		Map<String, Object> resp = new LinkedHashMap<>();
		resp.put("enabled", enabled);
		resp.put("remainingRecoveryCodes", remainingRecovery);
		resp.put("verifiedTime", enabled ? row.getVerifiedTime() : null);
		return resp;
	}

	/** 发起 TOTP 绑定（未确认前不启用）：生成 160-bit Base32 密钥与 otpauth URI */
	public Map<String, Object> setup(Long userId, String tenantId, String accountName) {
		if (userId == null) {
			throw new ServiceException("未获取到当前登录用户");
		}
		SysUserMfa existing = findByUser(userId);
		if (existing != null && Integer.valueOf(1).equals(existing.getEnabled())) {
			throw new ServiceException("当前账号已启用 TOTP 双因子认证，请先停用后再重新绑定");
		}
		String secret = generateSecret();
		String account = (accountName == null || accountName.isBlank()) ? String.valueOf(userId) : accountName.trim();
		TenantContext.ignore(() -> {
			if (existing == null) {
				SysUserMfa entity = new SysUserMfa();
				entity.setUserId(userId);
				entity.setTenantId(tenantId == null || tenantId.isBlank() ? "000000" : tenantId);
				entity.setMfaType(MFA_TYPE_TOTP);
				entity.setSecret(secret);
				entity.setEnabled(0);
				mfaMapper.insert(entity);
			} else {
				existing.setSecret(secret);
				existing.setEnabled(0);
				existing.setRecoveryCodes(null);
				existing.setVerifiedTime(null);
				existing.sanitizeForUpdate();
				mfaMapper.update(existing);
			}
			return null;
		});
		Map<String, Object> resp = new LinkedHashMap<>();
		resp.put("secret", secret);
		resp.put("otpauthUri", buildOtpAuthUri(issuer, account, secret));
		resp.put("issuer", issuer);
		resp.put("period", PERIOD_SECONDS);
		resp.put("digits", CODE_DIGITS);
		return resp;
	}

	/** 校验首个 TOTP 动态码后正式启用，并一次性返回 10 组明文恢复码（库内仅存 Argon2id 哈希） */
	public Map<String, Object> confirm(Long userId, String code) {
		SysUserMfa row = findByUser(userId);
		if (row == null || row.getSecret() == null || row.getSecret().isBlank()) {
			throw new ServiceException("请先发起 TOTP 绑定后再确认启用");
		}
		if (Integer.valueOf(1).equals(row.getEnabled())) {
			throw new ServiceException("当前账号已启用 TOTP 双因子认证");
		}
		if (!verifyAndBurnTotp(userId, row.getSecret(), code)) {
			throw new ServiceException("动态验证码不正确或已被使用，请核对认证器时间后重试");
		}
		List<String> plainRecoveryCodes = generateRecoveryCodes();
		List<String> hashed = new ArrayList<>(plainRecoveryCodes.size());
		for (String rc : plainRecoveryCodes) {
			hashed.add(passwordEncoder.encode(normalizeRecoveryCode(rc)));
		}
		row.setEnabled(1);
		row.setVerifiedTime(LocalDateTime.now(clock));
		row.setRecoveryCodes(writeRecoveryHashes(hashed));
		row.sanitizeForUpdate();
		TenantContext.ignore(() -> {
			mfaMapper.update(row);
			return null;
		});
		Map<String, Object> resp = new LinkedHashMap<>();
		resp.put("enabled", true);
		resp.put("recoveryCodes", plainRecoveryCodes);
		return resp;
	}

	/** 停用 TOTP：须先验证当前动态码或一次性恢复码 */
	public void disable(Long userId, String code) {
		SysUserMfa row = findByUser(userId);
		if (row == null || !Integer.valueOf(1).equals(row.getEnabled())) {
			throw new ServiceException("当前账号尚未启用 TOTP 双因子认证");
		}
		if (!verifyForLogin(userId, code)) {
			throw new ServiceException("动态验证码或恢复码不正确，无法停用 TOTP");
		}
		TenantContext.ignore(() -> {
			mfaMapper.deleteById(row.getId());
			return null;
		});
	}

	/** 登录二次校验入口：先按 6 位 TOTP 校验并原子防重放，不匹配则尝试核销一次性恢复码 */
	public boolean verifyForLogin(Long userId, String rawCode) {
		if (userId == null || rawCode == null || rawCode.isBlank()) {
			return false;
		}
		SysUserMfa row = findByUser(userId);
		if (row == null || !Integer.valueOf(1).equals(row.getEnabled())) {
			return false;
		}
		String trimmed = rawCode.trim();
		if (trimmed.matches("^\\d{6}$")) {
			return verifyAndBurnTotp(userId, row.getSecret(), trimmed);
		}
		return verifyAndBurnRecoveryCode(row, trimmed);
	}

	/** RFC 6238 动态码校验 + Redis 原子防重放（同 userId+step 仅允许通过一次） */
	boolean verifyAndBurnTotp(Long userId, String base32Secret, String code) {
		if (base32Secret == null || base32Secret.isBlank() || code == null || !code.trim().matches("^\\d{6}$")) {
			return false;
		}
		String candidate = code.trim();
		long currentStep = Math.floorDiv(clock.instant().getEpochSecond(), PERIOD_SECONDS);
		byte[] secretBytes = decodeBase32(base32Secret);
		long minStep = Math.max(0L, currentStep - ALLOWED_DRIFT_STEPS);
		long maxStep = currentStep + ALLOWED_DRIFT_STEPS;
		for (long step = minStep; step <= maxStep; step++) {
			String expected = computeTotp(secretBytes, step);
			if (MessageDigest.isEqual(
				expected.getBytes(StandardCharsets.US_ASCII),
				candidate.getBytes(StandardCharsets.US_ASCII))) {
				String replayKey = REPLAY_KEY_PREFIX + userId + ":" + step;
				Boolean firstUse = redis.opsForValue().setIfAbsent(replayKey, "1", REPLAY_TTL);
				return Boolean.TRUE.equals(firstUse);
			}
		}
		return false;
	}

	/** 一次性恢复码校验并原子烧毁 */
	private boolean verifyAndBurnRecoveryCode(SysUserMfa row, String rawCode) {
		String normalized = normalizeRecoveryCode(rawCode);
		if (normalized.length() < 6) {
			return false;
		}
		List<String> hashes = new ArrayList<>(readRecoveryHashes(row));
		for (int i = 0; i < hashes.size(); i++) {
			if (passwordEncoder.matches(normalized, hashes.get(i))) {
				hashes.remove(i);
				row.setRecoveryCodes(writeRecoveryHashes(hashes));
				row.sanitizeForUpdate();
				TenantContext.ignore(() -> {
					mfaMapper.update(row);
					return null;
				});
				return true;
			}
		}
		return false;
	}

	/** 按 RFC 4226 / RFC 6238 计算指定时间步长的 6 位 HMAC-SHA1 动态码（JDK Mac 原生实现） */
	public static String computeTotp(byte[] secret, long timeStep) {
		if (secret == null || secret.length == 0) {
			throw new IllegalArgumentException("TOTP 密钥不能为空");
		}
		if (timeStep < 0) {
			throw new IllegalArgumentException("TOTP 时间步长不能为负");
		}
		try {
			byte[] counter = ByteBuffer.allocate(8).putLong(timeStep).array();
			Mac mac = Mac.getInstance(HMAC_ALGORITHM);
			mac.init(new SecretKeySpec(secret, HMAC_ALGORITHM));
			byte[] hash = mac.doFinal(counter);
			int offset = hash[hash.length - 1] & 0x0f;
			int binary = ((hash[offset] & 0x7f) << 24)
				| ((hash[offset + 1] & 0xff) << 16)
				| ((hash[offset + 2] & 0xff) << 8)
				| (hash[offset + 3] & 0xff);
			return String.format(Locale.ROOT, "%06d", binary % CODE_MODULUS);
		} catch (GeneralSecurityException e) {
			throw new IllegalStateException("计算 TOTP 动态码失败", e);
		}
	}

	public static String computeTotpForSecret(String base32Secret, long epochSeconds) {
		return computeTotp(decodeBase32(base32Secret), Math.floorDiv(epochSeconds, PERIOD_SECONDS));
	}

	public static String buildOtpAuthUri(String issuer, String account, String base32Secret) {
		String safeIssuer = (issuer == null || issuer.isBlank()) ? "Mugsun" : issuer.trim();
		String label = urlEncode(safeIssuer) + ":" + urlEncode(account);
		return "otpauth://totp/" + label
			+ "?secret=" + urlEncode(base32Secret)
			+ "&issuer=" + urlEncode(safeIssuer)
			+ "&algorithm=SHA1&digits=" + CODE_DIGITS
			+ "&period=" + PERIOD_SECONDS;
	}

	private String generateSecret() {
		byte[] raw = new byte[20];
		random.nextBytes(raw);
		return encodeBase32(raw);
	}

	private List<String> generateRecoveryCodes() {
		List<String> codes = new ArrayList<>(RECOVERY_CODE_COUNT);
		for (int i = 0; i < RECOVERY_CODE_COUNT; i++) {
			StringBuilder sb = new StringBuilder(9);
			for (int j = 0; j < 8; j++) {
				if (j == 4) {
					sb.append('-');
				}
				sb.append(RECOVERY_ALPHABET[random.nextInt(RECOVERY_ALPHABET.length)]);
			}
			codes.add(sb.toString());
		}
		return codes;
	}

	static String normalizeRecoveryCode(String raw) {
		return raw.trim().replace("-", "").replace(" ", "").toUpperCase(Locale.ROOT);
	}

	private SysUserMfa findByUser(Long userId) {
		return TenantContext.ignore(() -> mfaMapper.selectOneByQuery(
			QueryWrapper.create().eq("user_id", userId).eq("mfa_type", MFA_TYPE_TOTP).orderBy("id", false)));
	}

	private List<String> readRecoveryHashes(SysUserMfa row) {
		if (row.getRecoveryCodes() == null || row.getRecoveryCodes().isBlank()) {
			return List.of();
		}
		try {
			List<String> list = objectMapper.readValue(row.getRecoveryCodes(), STRING_LIST);
			return list == null ? List.of() : list;
		} catch (Exception e) {
			return List.of();
		}
	}

	private String writeRecoveryHashes(List<String> hashes) {
		try {
			return objectMapper.writeValueAsString(hashes);
		} catch (Exception e) {
			throw new IllegalStateException("序列化恢复码失败", e);
		}
	}

	public static String encodeBase32(byte[] data) {
		return Base32.encode(data).replace("=", "");
	}

	public static byte[] decodeBase32(String base32) {
		String clean = base32.trim().replace("=", "").replace(" ", "").toUpperCase(Locale.ROOT);
		for (int i = 0; i < clean.length(); i++) {
			char ch = clean.charAt(i);
			if (!((ch >= 'A' && ch <= 'Z') || (ch >= '2' && ch <= '7'))) {
				throw new IllegalArgumentException("非法 Base32 字符");
			}
		}
		return Base32.decode(clean);
	}

	private static String urlEncode(String v) {
		return URLEncoder.encode(v, StandardCharsets.UTF_8).replace("+", "%20");
	}
}
