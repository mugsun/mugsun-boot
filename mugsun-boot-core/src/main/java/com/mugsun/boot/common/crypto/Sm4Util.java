package com.mugsun.boot.common.crypto;

import cn.hutool.crypto.SmUtil;
import cn.hutool.crypto.symmetric.SM4;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * SM4 国密对称加解密工具（字段加密用）：新写入统一采用认证加密 SM4-GCM（{@code gcm:<base64(12B-IV||密文||16B-Tag)>}），
 * 淘汰确定性 SM4-ECB 写入；解密侧同时透明兼容历史 SM4-ECB 密文与迁移前历史明文。
 * 等值与模糊检索不再依赖确定性密文，改由 {@link BlindIndexService} 的 HMAC-SM3 盲索引承担。
 */
public final class Sm4Util {

	private static final Logger log = LoggerFactory.getLogger(Sm4Util.class);

	/** SM4-GCM 密文前缀（区分新认证密文与历史 ECB Base64 密文） */
	public static final String GCM_PREFIX = "gcm:";
	private static final int GCM_IV_BYTES = 12;
	private static final int GCM_TAG_BITS = 128;
	private static final int GCM_MIN_RAW_BYTES = GCM_IV_BYTES + (GCM_TAG_BITS / 8);

	private static final BouncyCastleProvider BC_PROVIDER = new BouncyCastleProvider();
	private static final SecureRandom RANDOM = new SecureRandom();

	private static volatile byte[] rawKey;
	private static volatile SM4 sm4;

	private static final Pattern HEX32 = Pattern.compile("[0-9a-fA-F]{32}");
	private static final Pattern BASE64_16 = Pattern.compile("[A-Za-z0-9+/]{22}==");

	/** 启动以来解密失败（密钥失配或密文损坏）次数；迁移后核对应为 0 */
	private static final AtomicLong DECRYPT_FAILURES = new AtomicLong();

	private Sm4Util() {
	}

	/** 由 Spring 启动时以配置密钥初始化；格式见 {@link #parseKey(String)}，不合法直接拒绝启动 */
	static void init(String key) {
		initRaw(parseKey(key));
	}

	/**
	 * 解析 MUGSUN_SM4_KEY，只接受三种写法（先去掉前后空白）：
	 * <ol>
	 *   <li>32 位 hex（大小写均可）；</li>
	 *   <li>带填充的标准 base64，解码后正好 16 字节，且重新编码后与输入一致；</li>
	 *   <li>过渡期兼容：UTF-8 编码后正好 16 字节的旧写法（派生方式不变），用到时打 WARN，下一版移除。</li>
	 * </ol>
	 * 其他一律拒绝：不补零、不截断。旧版补零 / 截断过的短密钥数据用 {@link Sm4KeyMigrationTool} 迁移。
	 */
	public static byte[] parseKey(String key) {
		if (key == null || key.strip().isEmpty()) {
			throw new IllegalStateException("未配置 SM4 字段加密密钥 MUGSUN_SM4_KEY，拒绝启动");
		}
		String k = key.strip();
		if (HEX32.matcher(k).matches()) {
			return HexFormat.of().parseHex(k);
		}
		if (BASE64_16.matcher(k).matches()) {
			byte[] raw = Base64.getDecoder().decode(k);
			if (raw.length == 16 && Base64.getEncoder().encodeToString(raw).equals(k)) {
				return raw;
			}
		}
		byte[] utf8 = k.getBytes(StandardCharsets.UTF_8);
		if (utf8.length == 16) {
			log.warn("MUGSUN_SM4_KEY 使用旧的 16 字符写法，本版仍兼容、下一版只接受 32 位 hex；"
				+ "请按文档「不兼容变更」用迁移工具换成 openssl rand -hex 16 生成的新密钥");
			return utf8;
		}
		throw new IllegalStateException("MUGSUN_SM4_KEY 格式不对：须为 32 位 hex、解码后 16 字节的标准 base64，"
			+ "或过渡期的 16 字符旧写法；不补零不截断，拒绝启动");
	}

	/** 旧版（本版之前）的派生方式：UTF-8 字节不足补零、超出截断。只给离线迁移工具还原旧数据用 */
	static byte[] legacyPaddedKey(String key) {
		return Arrays.copyOf(key.getBytes(StandardCharsets.UTF_8), 16);
	}

	/** 供同包组件（如 BlindIndexService 开发态 HKDF 子密钥派生）获取主密钥防御副本 */
	static byte[] currentRawKeyCopy() {
		byte[] k = rawKey;
		return k == null ? null : k.clone();
	}

	/** 当前密钥能否解开这条密文（支持 GCM 与历史 ECB；不计失败、不打日志；解出非法 UTF-8 也算解不开）。启动自检用 */
	static boolean canDecrypt(String cipher) {
		if (cipher == null || cipher.isEmpty()) {
			return false;
		}
		try {
			if (cipher.startsWith(GCM_PREFIX)) {
				byte[] k = rawKey;
				return k != null && decryptGcmWithKey(k, cipher) != null;
			}
			byte[] raw = sm4.decrypt(cipher);
			StandardCharsets.UTF_8.newDecoder()
				.onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
				.onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
				.decode(ByteBuffer.wrap(raw));
			return true;
		} catch (Exception e) {
			return false;
		}
	}

	/** 启动以来解密失败次数（迁移核对用） */
	public static long decryptFailures() {
		return DECRYPT_FAILURES.get();
	}

	/** SM4-GCM 密钥是否已就绪（供安全合规自检使用，不暴露密钥字节） */
	public static boolean isInitialized() {
		return rawKey != null;
	}

	/** 以 16 字节原始密钥初始化（本地开发密钥文件用） */
	static void initRaw(byte[] key) {
		if (key == null || key.length != 16) {
			throw new IllegalStateException("SM4 密钥须正好 16 字节");
		}
		byte[] copy = key.clone();
		rawKey = copy;
		sm4 = SmUtil.sm4(copy.clone());
	}

	/** 加密为 SM4-GCM 认证密文（{@code gcm:...}）；null 原样返回。全仓不再产出新的 SM4-ECB 密文 */
	public static String encrypt(String plain) {
		return encryptGcm(plain);
	}

	/** 使用 SM4-GCM + 随机 12 字节 IV 加密为认证密文（每次加密结果均不同） */
	public static String encryptGcm(String plain) {
		if (plain == null) {
			return null;
		}
		byte[] key = rawKey;
		if (key == null) {
			throw new IllegalStateException("SM4 字段加密密钥尚未初始化");
		}
		return encryptGcmWithKey(key, plain);
	}

	static String encryptGcmWithKey(byte[] key, String plain) {
		if (plain == null) {
			return null;
		}
		try {
			byte[] iv = new byte[GCM_IV_BYTES];
			RANDOM.nextBytes(iv);
			Cipher cipher = Cipher.getInstance("SM4/GCM/NoPadding", BC_PROVIDER);
			cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "SM4"), new GCMParameterSpec(GCM_TAG_BITS, iv));
			byte[] encrypted = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
			byte[] combined = new byte[iv.length + encrypted.length];
			System.arraycopy(iv, 0, combined, 0, iv.length);
			System.arraycopy(encrypted, 0, combined, iv.length, encrypted.length);
			return GCM_PREFIX + Base64.getEncoder().encodeToString(combined);
		} catch (Exception e) {
			throw new IllegalStateException("SM4-GCM 加密失败", e);
		}
	}

	static String decryptGcmWithKey(byte[] key, String gcmCipher) {
		if (gcmCipher == null || !gcmCipher.startsWith(GCM_PREFIX)) {
			return null;
		}
		try {
			byte[] combined = Base64.getDecoder().decode(gcmCipher.substring(GCM_PREFIX.length()));
			if (combined.length < GCM_MIN_RAW_BYTES) {
				return null;
			}
			byte[] iv = Arrays.copyOfRange(combined, 0, GCM_IV_BYTES);
			byte[] body = Arrays.copyOfRange(combined, GCM_IV_BYTES, combined.length);
			Cipher cipher = Cipher.getInstance("SM4/GCM/NoPadding", BC_PROVIDER);
			cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "SM4"), new GCMParameterSpec(GCM_TAG_BITS, iv));
			byte[] plain = cipher.doFinal(body);
			return StandardCharsets.UTF_8.newDecoder()
				.onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
				.onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
				.decode(ByteBuffer.wrap(plain)).toString();
		} catch (Exception e) {
			return null;
		}
	}

	/**
	 * 解密密文（透明支持 {@code gcm:...} 认证密文与历史 SM4-ECB 密文）；null/空原样返回。
	 * 密钥失配/密文篡改时 fail-loud（error 日志 + 返回 null），绝不下行密文；
	 * 历史明文（加密上线前落库的非密文形态值）原样放行。
	 */
	public static String decrypt(String cipher) {
		if (cipher == null || cipher.isEmpty()) {
			return cipher;
		}
		if (cipher.startsWith(GCM_PREFIX)) {
			byte[] key = rawKey;
			String plain = key == null ? null : decryptGcmWithKey(key, cipher);
			if (plain != null) {
				return plain;
			}
			DECRYPT_FAILURES.incrementAndGet();
			log.error("SM4-GCM 解密或认证标签校验失败，已按 fail-closed 置空：len={}", cipher.length());
			return null;
		}
		try {
			return sm4.decryptStr(cipher, StandardCharsets.UTF_8);
		} catch (Exception e) {
			if (looksLikeCipher(cipher)) {
				DECRYPT_FAILURES.incrementAndGet();
				log.error("SM4 解密失败（密钥失配或密文损坏），已按 fail-closed 置空：len={}", cipher.length());
				return null;
			}
			// 非密文形态（历史明文），原样返回
			return cipher;
		}
	}

	/** 密文形态判定（public：写侧防回写复用）：SM4-GCM 前缀密文或历史 16B 整倍 Base64 ECB 密文 */
	public static boolean looksLikeCipher(String v) {
		if (v == null || v.isEmpty()) {
			return false;
		}
		if (v.startsWith(GCM_PREFIX)) {
			try {
				byte[] raw = Base64.getDecoder().decode(v.substring(GCM_PREFIX.length()));
				return raw.length >= GCM_MIN_RAW_BYTES;
			} catch (Exception e) {
				return false;
			}
		}
		try {
			byte[] raw = cn.hutool.core.codec.Base64.decode(v);
			return raw.length >= 16 && raw.length % 16 == 0;
		} catch (Exception e) {
			return false;
		}
	}
}
