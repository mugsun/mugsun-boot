package com.mugsun.boot.auth;

import cn.dev33.satoken.stp.StpUtil;
import cn.dev33.satoken.stp.parameter.SaLoginParameter;
import cn.hutool.core.util.IdUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mugsun.boot.auth.spi.AuthAccount;
import com.mugsun.boot.auth.spi.AuthAccountPort;
import com.mugsun.boot.common.constant.AuthConstants;
import com.mugsun.boot.common.constant.MonitorConstants;
import com.mugsun.boot.common.web.ClientIpResolver;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.boot.tenant.TenantValidator;
import com.mugsun.core.tool.exception.ServiceException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 主登录双令牌会话：access 令牌由 Sa-Token 签发（短时效量级），本服务负责 refresh 令牌的
 * 签发与轮换（模式平移自 {@code OAuthService.refreshToken}：用后即删旧值、签发新值）。
 * <p>refresh 元数据存 Redis（与本工程 TwoFactor/OAuth 同一存储面，非新存储），键形如：
 * <ul>
 *   <li>{@code mugsun:auth:refresh:{refresh}} → {userId,tenantId,clientId,familyId,accessToken,accessTimeout}（TTL 30 天）</li>
 *   <li>{@code mugsun:auth:refresh:access:{accessToken}} → refresh（access 反查，供踢下线/登出监听回收）</li>
 *   <li>{@code mugsun:auth:refresh:family:{familyId}} → 当前 refresh（整族撤销定位）</li>
 *   <li>{@code mugsun:auth:refresh:used:{oldRefresh}} → 已轮换墓碑 {familyId,accessToken,refreshToken,accessTimeout,rotatedAt}（保留 600 秒）</li>
 * </ul>
 * 盗用检测：轮换后 60 秒 grace 窗内重用旧 refresh 且新 access 仍有效 → 按网络竞态返回当次轮换的那一对；
 * 超窗重用已轮换旧 refresh（或 grace 内新 access 已失效）→ 判定盗用，撤销整个会话族（当前 refresh + access 一并失效，须重新登录）。
 */
@Service
public class AuthTokenSessionService {

	/** access 令牌缺省有效期（秒）：2 小时 */
	public static final long ACCESS_TIMEOUT_DEFAULT = 7200L;
	/** access 令牌有效期下限（秒，与 OAuthClientController 校验同口径下限） */
	public static final long ACCESS_TIMEOUT_MIN = 60L;
	/** access 令牌有效期上限（秒）：2 小时短时效量级（不沿用 OAuth 客户端 30 天上限） */
	public static final long ACCESS_TIMEOUT_MAX = 7200L;
	/** 无操作活跃超时（秒）：30 分钟无请求即失效（主配置 activity-timeout 同口径，签发时显式写入防局部配置漂移） */
	public static final long ACTIVE_TIMEOUT_SECONDS = 1800L;
	/** refresh 有效期（秒）：30 天（轮换时滑动续期，与 OAuthService REFRESH_TTL 一致；无绝对上限，见类注释） */
	public static final long REFRESH_TTL_SECONDS = 2592000L;
	/** 轮换重用宽限（秒）：窗内重用旧 refresh 按竞态返回同对，超窗按盗用整族撤销 */
	public static final long ROTATE_GRACE_SECONDS = 60L;
	/** 已轮换墓碑保留（秒）：仅需覆盖 grace 判定窗口，留余量清理 */
	public static final long ROTATED_TOMBSTONE_SECONDS = 600L;
	/** 失效统一文案（不区分原因，防枚举探测） */
	public static final String EXPIRED_MESSAGE = "登录已失效，请重新登录";

	private static final String REFRESH_PREFIX = "mugsun:auth:refresh:";
	private static final String ACCESS_INDEX_PREFIX = "mugsun:auth:refresh:access:";
	private static final String FAMILY_INDEX_PREFIX = "mugsun:auth:refresh:family:";
	private static final String USED_PREFIX = "mugsun:auth:refresh:used:";
	private static final String CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
	private static final SecureRandom RANDOM = new SecureRandom();

	private final StringRedisTemplate redis;
	private final ObjectMapper objectMapper;
	private final AuthAccountPort authAccountPort;
	private final TenantValidator tenantValidator;

	public AuthTokenSessionService(StringRedisTemplate redis, ObjectMapper objectMapper,
								   AuthAccountPort authAccountPort, TenantValidator tenantValidator) {
		this.redis = redis;
		this.objectMapper = objectMapper;
		this.authAccountPort = authAccountPort;
		this.tenantValidator = tenantValidator;
	}

	/** 签发处统一收口：access 有效期钳制到 [60, 7200] 秒，null 走缺省 7200（不报错，存量大值客户端平滑收紧） */
	public static long clampAccessTimeout(Integer requested) {
		if (requested == null) {
			return ACCESS_TIMEOUT_DEFAULT;
		}
		if (requested < ACCESS_TIMEOUT_MIN) {
			return ACCESS_TIMEOUT_MIN;
		}
		return Math.min(requested.longValue(), ACCESS_TIMEOUT_MAX);
	}

	/** 一对令牌签发结果（access + 轮换后的新 refresh + access 有效期秒数） */
	public record TokenPair(String token, String refreshToken, long expiresIn) {
	}

	/**
	 * 新登录签发 refresh（新会话族）：access 已由登录方签发并写入，此处只登记元数据三件套。
	 */
	public String issueRefresh(Long userId, String tenantId, String clientId, String accessToken, long accessTimeout) {
		String familyId = IdUtil.fastSimpleUUID();
		return issueRefreshInFamily(userId, tenantId, clientId, accessToken, accessTimeout, familyId);
	}

	private String issueRefreshInFamily(Long userId, String tenantId, String clientId, String accessToken,
										long accessTimeout, String familyId) {
		String refresh = randomStr(48);
		Map<String, Object> meta = new LinkedHashMap<>();
		meta.put("userId", userId);
		meta.put("tenantId", tenantId);
		meta.put("clientId", clientId);
		meta.put("familyId", familyId);
		meta.put("accessToken", accessToken);
		meta.put("accessTimeout", accessTimeout);
		redis.opsForValue().set(REFRESH_PREFIX + refresh, writeJson(meta), Duration.ofSeconds(REFRESH_TTL_SECONDS));
		redis.opsForValue().set(ACCESS_INDEX_PREFIX + accessToken, refresh, Duration.ofSeconds(REFRESH_TTL_SECONDS));
		redis.opsForValue().set(FAMILY_INDEX_PREFIX + familyId, refresh, Duration.ofSeconds(REFRESH_TTL_SECONDS));
		return refresh;
	}

	/**
	 * 刷新轮换：校验旧 refresh 后签发新 access + 新 refresh 并删除旧 refresh（留墓碑供盗用检测）。
	 * 任一校验失败统一抛「登录已失效」；判定盗用时整族撤销。
	 */
	public TokenPair rotate(String presentedRefresh, HttpServletRequest request) {
		if (presentedRefresh == null || presentedRefresh.isBlank()) {
			throw new ServiceException(EXPIRED_MESSAGE);
		}
		String metaJson = redis.opsForValue().get(REFRESH_PREFIX + presentedRefresh);
		if (metaJson == null) {
			return rotateFromTombstone(presentedRefresh);
		}
		Map<String, Object> meta = readJson(metaJson);
		Long userId = toLong(meta.get("userId"));
		String tenantId = toStr(meta.get("tenantId"));
		String clientId = toStr(meta.get("clientId"));
		String familyId = toStr(meta.get("familyId"));
		String oldAccessToken = toStr(meta.get("accessToken"));
		long accessTimeout = toLongOr(meta.get("accessTimeout"), ACCESS_TIMEOUT_DEFAULT);
		AuthAccount user = requireUsableUser(userId, tenantId, familyId);
		String newAccessToken = loginNewAccess(user, tenantId, clientId, accessTimeout, request);
		String newRefresh = issueRefreshInFamily(user.id(), tenantId, clientId, newAccessToken, accessTimeout, familyId);
		// 旧值删除须在新记录落库后：先删旧 refresh 与其 access 索引（family 索引已指向新 refresh，不动），
		// 再注销旧 access —— 注销触发的下线监听按旧 access 反查时索引已空，空转不误杀新记录。
		redis.delete(REFRESH_PREFIX + presentedRefresh);
		if (oldAccessToken != null && !oldAccessToken.isBlank()) {
			redis.delete(ACCESS_INDEX_PREFIX + oldAccessToken);
		}
		Map<String, Object> tombstone = new LinkedHashMap<>();
		tombstone.put("familyId", familyId);
		tombstone.put("accessToken", newAccessToken);
		tombstone.put("refreshToken", newRefresh);
		tombstone.put("accessTimeout", accessTimeout);
		tombstone.put("rotatedAt", System.currentTimeMillis());
		redis.opsForValue().set(USED_PREFIX + presentedRefresh, writeJson(tombstone),
			Duration.ofSeconds(ROTATED_TOMBSTONE_SECONDS));
		if (oldAccessToken != null && !oldAccessToken.isBlank() && !oldAccessToken.equals(newAccessToken)) {
			try {
				StpUtil.logoutByTokenValue(oldAccessToken);
			} catch (Exception ignore) {
				// 旧 access 已自然过期等场景注销无操作，不影响轮换结果
			}
		}
		return new TokenPair(newAccessToken, newRefresh, accessTimeout);
	}

	/** 主记录已删后的重用判定：grace 窗内同对返回（竞态），超窗或对应 access 已失效按盗用整族撤销 */
	private TokenPair rotateFromTombstone(String presentedRefresh) {
		String tombJson = redis.opsForValue().get(USED_PREFIX + presentedRefresh);
		if (tombJson == null) {
			throw new ServiceException(EXPIRED_MESSAGE);
		}
		Map<String, Object> tomb = readJson(tombJson);
		String familyId = toStr(tomb.get("familyId"));
		String graceAccess = toStr(tomb.get("accessToken"));
		String graceRefresh = toStr(tomb.get("refreshToken"));
		long accessTimeout = toLongOr(tomb.get("accessTimeout"), ACCESS_TIMEOUT_DEFAULT);
		long rotatedAt = toLongOr(tomb.get("rotatedAt"), 0L);
		boolean inGrace = System.currentTimeMillis() - rotatedAt <= ROTATE_GRACE_SECONDS * 1000L;
		if (inGrace && graceAccess != null && !graceAccess.isBlank()
			&& graceRefresh != null && !graceRefresh.isBlank()
			&& StpUtil.getLoginIdByToken(graceAccess) != null) {
			return new TokenPair(graceAccess, graceRefresh, accessTimeout);
		}
		revokeFamily(familyId);
		throw new ServiceException(EXPIRED_MESSAGE);
	}

	/** 登出撤销：按 refresh 撤销其会话（连带注销对应 access）；已轮换旧值同样整族撤销（保守） */
	public void revokeByRefresh(String refreshToken) {
		if (refreshToken == null || refreshToken.isBlank()) {
			return;
		}
		String metaJson = redis.opsForValue().get(REFRESH_PREFIX + refreshToken);
		if (metaJson != null) {
			Map<String, Object> meta = readJson(metaJson);
			String familyId = toStr(meta.get("familyId"));
			String accessToken = toStr(meta.get("accessToken"));
			deleteRefreshRecord(refreshToken, meta);
			redis.delete(FAMILY_INDEX_PREFIX + familyId);
			logoutQuietly(accessToken);
			return;
		}
		String tombJson = redis.opsForValue().get(USED_PREFIX + refreshToken);
		if (tombJson != null) {
			revokeFamily(toStr(readJson(tombJson).get("familyId")));
		}
	}

	/**
	 * 按 access 反查回收（登出/踢下线监听回调）：删除该 access 对应的 refresh 与家族索引。
	 * 本方法禁止回调任何 StpUtil 注销类 API（防监听递归），仅清理 Redis 记录；异常吞掉只记日志语义由调用方承担。
	 */
	public void revokeByAccessToken(String accessToken) {
		if (accessToken == null || accessToken.isBlank()) {
			return;
		}
		String refresh = redis.opsForValue().get(ACCESS_INDEX_PREFIX + accessToken);
		redis.delete(ACCESS_INDEX_PREFIX + accessToken);
		if (refresh == null || refresh.isBlank()) {
			return;
		}
		String metaJson = redis.opsForValue().get(REFRESH_PREFIX + refresh);
		if (metaJson != null) {
			Map<String, Object> meta = readJson(metaJson);
			deleteRefreshRecord(refresh, meta);
			redis.delete(FAMILY_INDEX_PREFIX + toStr(meta.get("familyId")));
		} else {
			redis.delete(REFRESH_PREFIX + refresh);
		}
	}

	/** 整族撤销：删除当前 refresh 记录与两索引并注销其 access（注销在索引清除后执行，监听空转） */
	public void revokeFamily(String familyId) {
		if (familyId == null || familyId.isBlank()) {
			return;
		}
		String currentRefresh = redis.opsForValue().get(FAMILY_INDEX_PREFIX + familyId);
		redis.delete(FAMILY_INDEX_PREFIX + familyId);
		if (currentRefresh == null || currentRefresh.isBlank()) {
			return;
		}
		String metaJson = redis.opsForValue().get(REFRESH_PREFIX + currentRefresh);
		String accessToken = null;
		if (metaJson != null) {
			Map<String, Object> meta = readJson(metaJson);
			accessToken = toStr(meta.get("accessToken"));
			deleteRefreshRecord(currentRefresh, meta);
		} else {
			redis.delete(REFRESH_PREFIX + currentRefresh);
		}
		logoutQuietly(accessToken);
	}

	/** 删 refresh 主记录与 access 索引（不动 family 索引——轮换已写新值，整族撤销由调用方另删） */
	private void deleteRefreshRecord(String refresh, Map<String, Object> meta) {
		redis.delete(REFRESH_PREFIX + refresh);
		String accessToken = toStr(meta.get("accessToken"));
		if (accessToken != null && !accessToken.isBlank()) {
			redis.delete(ACCESS_INDEX_PREFIX + accessToken);
		}
	}

	private void logoutQuietly(String accessToken) {
		if (accessToken == null || accessToken.isBlank()) {
			return;
		}
		try {
			StpUtil.logoutByTokenValue(accessToken);
		} catch (Exception ignore) {
			// 已过期/已注销场景无操作
		}
	}

	/** 轮换换发前复核账号/租户仍可用：任何不满足都整族撤销并统一失效文案 */
	private AuthAccount requireUsableUser(Long userId, String tenantId, String familyId) {
		AuthAccount user = userId == null ? null : authAccountPort.findById(userId);
		if (user == null || user.status() == null || user.status() != 1) {
			revokeFamily(familyId);
			throw new ServiceException(EXPIRED_MESSAGE);
		}
		if (tenantValidator != null && tenantId != null && !tenantId.isBlank()) {
			String invalid = tenantValidator.validate(tenantId);
			if (invalid != null) {
				revokeFamily(familyId);
				throw new ServiceException(EXPIRED_MESSAGE);
			}
		}
		return user;
	}

	/** 换发新 access：与初次登录同口径（设备类型/IP/UA 终端扩展 + 会话租户与改密标记） */
	private String loginNewAccess(AuthAccount user, String tenantId, String clientId, long accessTimeout,
								  HttpServletRequest request) {
		String sessionTenant = tenantId == null || tenantId.isBlank() ? user.tenantId() : tenantId;
		StpUtil.login(user.id(), new SaLoginParameter()
			.setDeviceType(clientId)
			.setTimeout(accessTimeout)
			.setActiveTimeout(ACTIVE_TIMEOUT_SECONDS)
			.setTerminalExtra(MonitorConstants.TERMINAL_EXTRA_IP, ClientIpResolver.clientIp(request))
			.setTerminalExtra(MonitorConstants.TERMINAL_EXTRA_UA, truncateUa(request)));
		StpUtil.getSession().set(TenantContext.TENANT_SESSION_KEY, sessionTenant);
		StpUtil.getSession().set(AuthConstants.MUST_CHANGE_PASSWORD_SESSION_KEY,
			com.mugsun.boot.security.SecurityPolicyService.isMustChangePassword(user.mustChangePassword()));
		return StpUtil.getTokenValue();
	}

	private String truncateUa(HttpServletRequest request) {
		String ua = request == null ? null : request.getHeader("User-Agent");
		return ua != null && ua.length() > MonitorConstants.UA_MAX_LEN
			? ua.substring(0, MonitorConstants.UA_MAX_LEN) : ua;
	}

	private String randomStr(int len) {
		StringBuilder sb = new StringBuilder(len);
		for (int i = 0; i < len; i++) {
			sb.append(CHARS.charAt(RANDOM.nextInt(CHARS.length())));
		}
		return sb.toString();
	}

	private String writeJson(Map<String, Object> map) {
		try {
			return objectMapper.writeValueAsString(map);
		} catch (Exception e) {
			throw new ServiceException(EXPIRED_MESSAGE);
		}
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> readJson(String json) {
		try {
			return objectMapper.readValue(json, Map.class);
		} catch (Exception e) {
			throw new ServiceException(EXPIRED_MESSAGE);
		}
	}

	private static Long toLong(Object v) {
		if (v instanceof Number n) {
			return n.longValue();
		}
		if (v == null) {
			return null;
		}
		try {
			return Long.valueOf(v.toString());
		} catch (NumberFormatException e) {
			return null;
		}
	}

	private static long toLongOr(Object v, long fallback) {
		Long parsed = toLong(v);
		return parsed == null ? fallback : parsed;
	}

	private static String toStr(Object v) {
		return v == null ? null : v.toString();
	}
}
