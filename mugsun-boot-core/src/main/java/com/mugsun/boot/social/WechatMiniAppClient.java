package com.mugsun.boot.social;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mugsun.boot.common.sms.SmsGateway;
import com.mugsun.core.tool.exception.ServiceException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * 微信小程序高可用客户端（零新增依赖，基于 JDK 21 {@link HttpClient}）：
 * <ul>
 *   <li>使用 {@code POST /cgi-bin/stable_token} 获取中控凭证（绝不调用易覆写失效的旧版 {@code cgi-bin/token}）；</li>
 *   <li>Redis 分布式缓存（提前 300s 过期安全阈值）+ 分布式锁（SET NX EX）+ 双重检查，无 Redis 时降级进程内锁+缓存；</li>
 *   <li>{@code sns/jscode2session} 仅提取 {@code openid}/{@code unionid}，绝不返回或记录 {@code session_key}；</li>
 *   <li>{@code wxa/business/getuserphonenumber} 遇 {@code 40001}/{@code 42001} 自动清缓存并至多重试 1 次。</li>
 * </ul>
 */
@Component
public class WechatMiniAppClient {

	private static final Logger log = LoggerFactory.getLogger(WechatMiniAppClient.class);

	private static final String TOKEN_KEY_PREFIX = "mugsun:wechat:miniapp:stable_token:";
	private static final String LOCK_KEY_PREFIX = "mugsun:wechat:miniapp:stable_token:lock:";
	/** 提前 300 秒过期安全阈值，规避临界点并发失效 */
	private static final long SAFETY_MARGIN_SECONDS = 300L;
	private static final long MIN_CACHE_SECONDS = 60L;
	private static final long LOCK_TTL_SECONDS = 15L;
	private static final int ERR_INVALID_CREDENTIAL = 40001;
	private static final int ERR_EXPIRED_TOKEN = 42001;
	/** 原子 CAS 解锁 Lua 脚本：仅值匹配当前持锁 owner 时删除，防止 GC 停顿误删他人锁 */
	static final DefaultRedisScript<Long> UNLOCK_SCRIPT = new DefaultRedisScript<>(
		"if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
		Long.class
	);
	private static final Pattern SENSITIVE_QUERY_PARAM = Pattern.compile("(?i)(secret|access_token)=[^&\\s\"']+");

	private final WechatMiniAppProperties props;
	private final ObjectMapper objectMapper;
	private final StringRedisTemplate redis;
	private final HttpClient httpClient;

	private final ReentrantLock localLock = new ReentrantLock();
	private volatile String localToken;
	private volatile long localExpireAtMs;

	@Autowired
	public WechatMiniAppClient(WechatMiniAppProperties props, ObjectMapper objectMapper,
							   ObjectProvider<StringRedisTemplate> redisProvider) {
		this(props, objectMapper, redisProvider == null ? null : redisProvider.getIfAvailable());
	}

	public WechatMiniAppClient(WechatMiniAppProperties props, ObjectMapper objectMapper,
							   StringRedisTemplate redis) {
		this.props = props;
		this.objectMapper = objectMapper;
		this.redis = redis;
		this.httpClient = HttpClient.newBuilder()
			.connectTimeout(Duration.ofMillis(props.getConnectTimeoutMs()))
			.build();
	}

	/** 微信 jscode2session 精简结果（严禁暴露 session_key） */
	public record MiniAppSession(String openId, String unionId) {
	}

	/**
	 * 凭小程序 {@code wx.login()} 返回的一次性 code 换取 openId 与 unionId。
	 * 严禁返回、存储或日志打印 {@code session_key}。
	 */
	public MiniAppSession code2Session(String loginCode) {
		requireConfigured();
		if (loginCode == null || loginCode.isBlank()) {
			throw new ServiceException("微信登录凭证不能为空");
		}
		String url = baseUrl() + "/sns/jscode2session"
			+ "?appid=" + encode(props.getAppId())
			+ "&secret=" + encode(props.getAppSecret())
			+ "&js_code=" + encode(loginCode.trim())
			+ "&grant_type=authorization_code";
		JsonNode root = executeGet(url, "微信登录凭证校验失败，请重试");
		int errcode = root.path("errcode").asInt(0);
		if (errcode != 0) {
			log.warn("微信小程序 jscode2session 失败 errcode={} errmsg={}", errcode, root.path("errmsg").asText(""));
			throw new ServiceException("微信登录凭证无效或已过期，请重试");
		}
		String openId = root.path("openid").asText("").trim();
		if (openId.isEmpty()) {
			log.warn("微信小程序 jscode2session 返回缺少 openid");
			throw new ServiceException("微信登录凭证无效或已过期，请重试");
		}
		String unionId = root.path("unionid").asText("").trim();
		return new MiniAppSession(openId, unionId.isEmpty() ? null : unionId);
	}

	/**
	 * 凭前端 {@code <button open-type="getPhoneNumber">} 返回的一次性 {@code phoneCode} 换取真实手机号。
	 * 遇微信 {@code 40001}/{@code 42001} 令牌失效时自动清缓存并重试一次（最多重试 1 次防死循环）。
	 */
	public String getPhoneNumber(String phoneCode) {
		requireConfigured();
		if (phoneCode == null || phoneCode.isBlank()) {
			throw new ServiceException("请先授权手机号后再登录");
		}
		return fetchPhoneNumber(phoneCode.trim(), false);
	}

	/** 获取稳定版接口调用凭据（优先命中缓存；缓存未命中经分布式锁/本地锁双检刷新） */
	public String getStableAccessToken(boolean forceRefresh) {
		requireConfigured();
		if (!forceRefresh) {
			String cached = readCachedToken();
			if (cached != null) {
				return cached;
			}
		}
		if (redis != null) {
			return refreshWithRedisLock(forceRefresh);
		}
		return refreshWithLocalLock(forceRefresh);
	}

	/** 主动失效本地与 Redis 缓存的稳定令牌 */
	public void evictAccessToken() {
		localToken = null;
		localExpireAtMs = 0L;
		if (redis != null) {
			try {
				redis.delete(tokenKey());
			} catch (Exception e) {
				log.warn("清理微信 stable_token Redis 缓存失败：{}", e.getMessage());
			}
		}
	}

	private String fetchPhoneNumber(String phoneCode, boolean retried) {
		String accessToken = getStableAccessToken(retried);
		String url = baseUrl() + "/wxa/business/getuserphonenumber?access_token=" + encode(accessToken);
		JsonNode root = executePostJson(url, Map.of("code", phoneCode), "获取微信手机号失败，请重试");
		int errcode = root.path("errcode").asInt(0);
		if ((errcode == ERR_INVALID_CREDENTIAL || errcode == ERR_EXPIRED_TOKEN) && !retried) {
			log.warn("微信 getuserphonenumber 令牌失效 errcode={}，清缓存并刷新重试一次", errcode);
			evictAccessToken();
			return fetchPhoneNumber(phoneCode, true);
		}
		if (errcode != 0) {
			log.warn("微信 getuserphonenumber 失败 errcode={} errmsg={}", errcode, root.path("errmsg").asText(""));
			throw new ServiceException("获取微信手机号失败，请重试");
		}
		JsonNode info = root.path("phone_info");
		String rawPhone = info.path("purePhoneNumber").asText("").trim();
		if (rawPhone.isEmpty()) {
			rawPhone = info.path("phoneNumber").asText("").trim();
		}
		String normalized = SmsGateway.normalizePhone(rawPhone);
		if (normalized == null) {
			throw new ServiceException("获取微信手机号失败，请重试");
		}
		return normalized;
	}

	private String refreshWithRedisLock(boolean forceRefresh) {
		String lockKey = lockKey();
		String owner = UUID.randomUUID().toString();
		boolean locked = false;
		try {
			for (int attempt = 0; attempt < 20; attempt++) {
				Boolean ok = redis.opsForValue().setIfAbsent(lockKey, owner, Duration.ofSeconds(LOCK_TTL_SECONDS));
				if (Boolean.TRUE.equals(ok)) {
					locked = true;
					break;
				}
				if (!forceRefresh) {
					String cached = readCachedToken();
					if (cached != null) {
						return cached;
					}
				}
				Thread.sleep(100L);
			}
			// 双重检查：持锁后再看一次缓存，避免并发击穿
			if (!forceRefresh) {
				String cached = readCachedToken();
				if (cached != null) {
					return cached;
				}
			}
			return requestAndCacheStableToken(forceRefresh);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new ServiceException("微信服务暂时不可用，请稍后再试");
		} catch (ServiceException e) {
			throw e;
		} catch (Exception e) {
			log.warn("Redis 刷新微信 stable_token 异常，降级本地锁：{}", e.getMessage());
			return refreshWithLocalLock(forceRefresh);
		} finally {
			if (locked) {
				try {
					redis.execute(UNLOCK_SCRIPT, List.of(lockKey), owner);
				} catch (Exception ignored) {
				}
			}
		}
	}

	private String refreshWithLocalLock(boolean forceRefresh) {
		localLock.lock();
		try {
			if (!forceRefresh) {
				String cached = readLocalToken();
				if (cached != null) {
					return cached;
				}
			}
			return requestAndCacheStableToken(forceRefresh);
		} finally {
			localLock.unlock();
		}
	}

	private String requestAndCacheStableToken(boolean forceRefresh) {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("grant_type", "client_credential");
		body.put("appid", props.getAppId());
		body.put("secret", props.getAppSecret());
		body.put("force_refresh", forceRefresh);
		JsonNode root = executePostJson(baseUrl() + "/cgi-bin/stable_token", body, "微信服务暂时不可用，请稍后再试");
		int errcode = root.path("errcode").asInt(0);
		if (errcode != 0) {
			log.warn("获取微信 stable_token 失败 errcode={} errmsg={}", errcode, root.path("errmsg").asText(""));
			throw new ServiceException("微信服务暂时不可用，请稍后再试");
		}
		String token = root.path("access_token").asText("").trim();
		long expiresIn = root.path("expires_in").asLong(7200L);
		if (token.isEmpty()) {
			throw new ServiceException("微信服务暂时不可用，请稍后再试");
		}
		long cacheSec = Math.max(MIN_CACHE_SECONDS, expiresIn - SAFETY_MARGIN_SECONDS);
		writeCachedToken(token, cacheSec);
		return token;
	}

	private String readCachedToken() {
		if (redis != null) {
			try {
				String v = redis.opsForValue().get(tokenKey());
				if (v != null && !v.isBlank()) {
					return v;
				}
			} catch (Exception e) {
				log.warn("读取微信 stable_token Redis 缓存失败：{}", e.getMessage());
			}
		}
		return readLocalToken();
	}

	private String readLocalToken() {
		String t = localToken;
		if (t != null && !t.isBlank() && System.currentTimeMillis() < localExpireAtMs) {
			return t;
		}
		return null;
	}

	private void writeCachedToken(String token, long ttlSeconds) {
		localToken = token;
		localExpireAtMs = System.currentTimeMillis() + ttlSeconds * 1000L;
		if (redis != null) {
			try {
				redis.opsForValue().set(tokenKey(), token, Duration.ofSeconds(ttlSeconds));
			} catch (Exception e) {
				log.warn("写入微信 stable_token Redis 缓存失败：{}", e.getMessage());
			}
		}
	}

	private JsonNode executeGet(String url, String errorMsg) {
		try {
			HttpRequest req = HttpRequest.newBuilder(URI.create(url))
				.timeout(Duration.ofMillis(props.getReadTimeoutMs()))
				.GET()
				.build();
			HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
				log.warn("微信 GET 接口返回非 2xx：status={}", resp.statusCode());
				throw new ServiceException(errorMsg);
			}
			return objectMapper.readTree(resp.body());
		} catch (ServiceException e) {
			throw e;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new ServiceException(errorMsg);
		} catch (Exception e) {
			log.warn("调用微信 GET 接口异常：{}", sanitizeErrorMessage(e));
			throw new ServiceException(errorMsg);
		}
	}

	private JsonNode executePostJson(String url, Map<String, Object> body, String errorMsg) {
		try {
			String payload = objectMapper.writeValueAsString(body);
			HttpRequest req = HttpRequest.newBuilder(URI.create(url))
				.timeout(Duration.ofMillis(props.getReadTimeoutMs()))
				.header("Content-Type", "application/json; charset=UTF-8")
				.POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
				.build();
			HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
				log.warn("微信 POST 接口返回非 2xx：status={}", resp.statusCode());
				throw new ServiceException(errorMsg);
			}
			return objectMapper.readTree(resp.body());
		} catch (ServiceException e) {
			throw e;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new ServiceException(errorMsg);
		} catch (Exception e) {
			log.warn("调用微信 POST 接口异常：{}", sanitizeErrorMessage(e));
			throw new ServiceException(errorMsg);
		}
	}

	/** 对异常信息脱敏，避免带 secret / access_token 的请求 URL 落入日志 */
	static String sanitizeErrorMessage(Throwable e) {
		if (e == null) {
			return "unknown";
		}
		String msg = e.getMessage();
		if (msg == null || msg.isBlank()) {
			return e.getClass().getSimpleName();
		}
		return e.getClass().getSimpleName() + ": " + SENSITIVE_QUERY_PARAM.matcher(msg).replaceAll("$1=***");
	}

	private void requireConfigured() {
		if (!props.isEnabled()) {
			throw new ServiceException("微信小程序登录未启用");
		}
		if (props.getAppId().isBlank() || props.getAppSecret().isBlank()) {
			throw new ServiceException("微信小程序参数未配置完整，请联系管理员");
		}
	}

	private String baseUrl() {
		String u = props.getApiBaseUrl();
		return u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
	}

	private String tokenKey() {
		return TOKEN_KEY_PREFIX + props.getAppId();
	}

	private String lockKey() {
		return LOCK_KEY_PREFIX + props.getAppId();
	}

	private static String encode(String v) {
		return URLEncoder.encode(v == null ? "" : v, StandardCharsets.UTF_8);
	}
}
