package com.mugsun.boot.social;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import com.mugsun.core.tool.exception.ServiceException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 微信小程序客户端测试（本地 Mock HTTP Server）：
 * 验证 stable_token 缓存与 force_refresh、jscode2session 不暴露 session_key、
 * getuserphonenumber 遇 40001 自动刷新重试 1 次及防死循环。
 */
class WechatMiniAppClientTest {

	private HttpServer server;
	private ObjectMapper objectMapper;
	private WechatMiniAppClient client;

	private final AtomicInteger stableTokenCalls = new AtomicInteger();
	private final List<Boolean> forceRefreshSeen = new ArrayList<>();
	private final AtomicInteger phoneCalls = new AtomicInteger();
	private final AtomicReference<String> phoneMode = new AtomicReference<>("ok");
	private final AtomicReference<String> sessionMode = new AtomicReference<>("ok");

	@BeforeEach
	void setUp() throws Exception {
		objectMapper = JsonMapper.builder().build();
		server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);

		server.createContext("/cgi-bin/stable_token", ex -> {
			int n = stableTokenCalls.incrementAndGet();
			String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			JsonNode req = objectMapper.readTree(body);
			forceRefreshSeen.add(req.path("force_refresh").asBoolean(false));
			String resp = "{\"access_token\":\"tok-" + n + "\",\"expires_in\":7200}";
			respond(ex, 200, resp);
		});

		server.createContext("/sns/jscode2session", ex -> {
			if ("invalid".equals(sessionMode.get())) {
				respond(ex, 200, "{\"errcode\":40029,\"errmsg\":\"invalid code\"}");
				return;
			}
			respond(ex, 200, "{\"openid\":\"o-open-1\",\"unionid\":\"u-union-9\",\"session_key\":\"TOP_SECRET_KEY\"}");
		});

		server.createContext("/wxa/business/getuserphonenumber", ex -> {
			int n = phoneCalls.incrementAndGet();
			String query = ex.getRequestURI().getQuery();
			String mode = phoneMode.get();
			if ("expire_once".equals(mode) && n == 1) {
				respond(ex, 200, "{\"errcode\":40001,\"errmsg\":\"invalid credential\"}");
				return;
			}
			if ("always_40001".equals(mode)) {
				respond(ex, 200, "{\"errcode\":40001,\"errmsg\":\"invalid credential\"}");
				return;
			}
			String resp = "{\"errcode\":0,\"errmsg\":\"ok\",\"phone_info\":{\"phoneNumber\":\"+8613912345678\","
				+ "\"purePhoneNumber\":\"13912345678\",\"countryCode\":\"86\",\"tokenSeen\":\"" + query + "\"}}";
			respond(ex, 200, resp);
		});

		server.start();
		int port = server.getAddress().getPort();

		WechatMiniAppProperties props = new WechatMiniAppProperties();
		props.setEnabled(true);
		props.setAppId("wx_test_appid");
		props.setAppSecret("wx_test_secret");
		props.setApiBaseUrl("http://127.0.0.1:" + port);
		client = new WechatMiniAppClient(props, objectMapper, (org.springframework.data.redis.core.StringRedisTemplate) null);
	}

	@AfterEach
	void tearDown() {
		if (server != null) {
			server.stop(0);
		}
	}

	private static void respond(com.sun.net.httpserver.HttpExchange ex, int status, String json) throws IOException {
		byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
		ex.getResponseHeaders().add("Content-Type", "application/json");
		ex.sendResponseHeaders(status, bytes.length);
		ex.getResponseBody().write(bytes);
		ex.close();
	}

	@Test
	@DisplayName("stable_token 命中缓存不重复拉取，forceRefresh=true 强制刷新")
	void stableTokenCachesAndForceRefreshes() {
		assertThat(client.getStableAccessToken(false)).isEqualTo("tok-1");
		assertThat(client.getStableAccessToken(false)).isEqualTo("tok-1");
		assertThat(stableTokenCalls.get()).isEqualTo(1);
		assertThat(forceRefreshSeen).containsExactly(false);

		assertThat(client.getStableAccessToken(true)).isEqualTo("tok-2");
		assertThat(stableTokenCalls.get()).isEqualTo(2);
		assertThat(forceRefreshSeen).containsExactly(false, true);
	}

	@Test
	@DisplayName("code2Session 仅提取 openId 与 unionId，绝不暴露 session_key，错误码拒绝")
	void code2SessionExtractsOpenIdAndUnionIdWithoutSessionKey() {
		WechatMiniAppClient.MiniAppSession s = client.code2Session("wx-login-code");
		assertThat(s.openId()).isEqualTo("o-open-1");
		assertThat(s.unionId()).isEqualTo("u-union-9");
		assertThat(s.toString()).doesNotContain("TOP_SECRET_KEY");

		sessionMode.set("invalid");
		assertThatThrownBy(() -> client.code2Session("bad-code"))
			.isInstanceOf(ServiceException.class).hasMessageContaining("微信登录凭证无效");
	}

	@Test
	@DisplayName("getPhoneNumber 遇 40001 自动清缓存并 force_refresh 重试一次成功；持续 40001 最多重试一次防死循环")
	void getPhoneNumberRetriesOnceOn40001AndStopsOnPersistentError() {
		phoneMode.set("expire_once");
		String phone = client.getPhoneNumber("phone-code-1");
		assertThat(phone).isEqualTo("13912345678");
		assertThat(phoneCalls.get()).isEqualTo(2);
		assertThat(stableTokenCalls.get()).isEqualTo(2);
		assertThat(forceRefreshSeen).containsExactly(false, true);

		// 持续 40001：清缓存后只重试 1 次（总计 2 次 phone 请求），绝不死循环
		phoneCalls.set(0);
		phoneMode.set("always_40001");
		assertThatThrownBy(() -> client.getPhoneNumber("phone-code-2"))
			.isInstanceOf(ServiceException.class).hasMessageContaining("获取微信手机号失败");
		assertThat(phoneCalls.get()).isEqualTo(2);
	}

	@Test
	@DisplayName("Redis 分布式锁解锁使用原子 Lua CAS 脚本，绝不非原子 get+delete")
	@SuppressWarnings("unchecked")
	void redisLockUsesAtomicLuaCasUnlock() {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		ValueOperations<String, String> ops = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(ops);
		when(ops.get(anyString())).thenReturn(null);
		when(ops.setIfAbsent(eq("mugsun:wechat:miniapp:stable_token:lock:wx_test_appid"),
			anyString(), any(Duration.class))).thenReturn(Boolean.TRUE);
		when(redis.execute(eq(WechatMiniAppClient.UNLOCK_SCRIPT),
			eq(List.of("mugsun:wechat:miniapp:stable_token:lock:wx_test_appid")), anyString())).thenReturn(1L);

		WechatMiniAppProperties props = new WechatMiniAppProperties();
		props.setEnabled(true);
		props.setAppId("wx_test_appid");
		props.setAppSecret("wx_test_secret");
		props.setApiBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
		WechatMiniAppClient redisClient = new WechatMiniAppClient(props, objectMapper, redis);

		assertThat(redisClient.getStableAccessToken(false)).isEqualTo("tok-1");
		verify(redis).execute(eq(WechatMiniAppClient.UNLOCK_SCRIPT),
			eq(List.of("mugsun:wechat:miniapp:stable_token:lock:wx_test_appid")), anyString());
		verify(redis, never()).delete("mugsun:wechat:miniapp:stable_token:lock:wx_test_appid");
	}

	@Test
	@DisplayName("异常日志脱敏彻底剥离 URL 中的 secret 与 access_token")
	void sanitizeErrorMessageMasksSecretsAndAccessTokens() {
		Throwable ex = new IllegalArgumentException(
			"Invalid URI: https://api.weixin.qq.com/sns/jscode2session?appid=wx1&secret=MY_SECRET_999&access_token=TOK_ABC_888&js_code=c1");
		String sanitized = WechatMiniAppClient.sanitizeErrorMessage(ex);
		assertThat(sanitized)
			.contains("IllegalArgumentException")
			.contains("secret=***")
			.contains("access_token=***")
			.doesNotContain("MY_SECRET_999", "TOK_ABC_888");
	}
}
