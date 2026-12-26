package com.mugsun.boot.auth;

import cn.dev33.satoken.session.SaSession;
import cn.dev33.satoken.stp.StpUtil;
import cn.dev33.satoken.stp.parameter.SaLoginParameter;
import tools.jackson.databind.ObjectMapper;
import com.mugsun.boot.support.TestJson;
import com.mugsun.boot.auth.spi.AuthAccount;
import com.mugsun.boot.auth.spi.AuthAccountPort;
import com.mugsun.boot.tenant.TenantValidator;
import com.mugsun.core.tool.exception.ServiceException;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 主登录双令牌轮换：旧 refresh 用后失效、新对可用、grace 内同对返回、超窗重用整族撤销、踢线回收不反噬。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AuthTokenSessionServiceTest {

	private static final String R_PREFIX = "mugsun:auth:refresh:";
	private static final String A_PREFIX = "mugsun:auth:refresh:access:";
	private static final String F_PREFIX = "mugsun:auth:refresh:family:";
	private static final String U_PREFIX = "mugsun:auth:refresh:used:";

	@Mock
	private StringRedisTemplate redis;
	@Mock
	private ValueOperations<String, String> values;
	@Mock
	private AuthAccountPort authAccountPort;
	@Mock
	private TenantValidator tenantValidator;
	@Mock
	private HttpServletRequest request;
	@Mock
	private SaSession saSession;

	private final Map<String, String> store = new HashMap<>();
	private final AtomicInteger seq = new AtomicInteger();
	private final AtomicReference<String> currentAccess = new AtomicReference<>("access-0");
	private final AtomicReference<Object> graceLoginId = new AtomicReference<>();

	private MockedStatic<StpUtil> stp;
	private AuthTokenSessionService service;

	@BeforeEach
	void setUp() {
		store.clear();
		seq.set(0);
		currentAccess.set("access-0");
		graceLoginId.set(null);
		when(redis.opsForValue()).thenReturn(values);
		when(values.get(anyString())).thenAnswer(inv -> store.get(inv.getArgument(0)));
		doAnswer(inv -> {
			store.put(inv.getArgument(0), inv.getArgument(1));
			return null;
		}).when(values).set(anyString(), anyString(), any(Duration.class));
		when(redis.delete(anyString())).thenAnswer(inv -> store.remove(inv.getArgument(0)) != null);
		when(authAccountPort.findById(1L)).thenReturn(enabledUser());
		when(tenantValidator.validate(anyString())).thenReturn(null);

		stp = mockStatic(StpUtil.class);
		// loginNewAccess 每次登录后恰取一次 getTokenValue 模拟新 access 递增（login 本身空转）
		stp.when(StpUtil::getTokenValue).thenAnswer(inv -> "access-" + seq.incrementAndGet());
		stp.when(StpUtil::getSession).thenReturn(saSession);
		stp.when(() -> StpUtil.getLoginIdByToken(anyString())).thenAnswer(inv -> graceLoginId.get());

		service = new AuthTokenSessionService(redis, TestJson.prodObjectMapper(), authAccountPort, tenantValidator);
	}

	@AfterEach
	void tearDown() {
		stp.close();
	}

	private AuthAccount enabledUser() {
		return enabledUser(1L);
	}

	private AuthAccount enabledUser(long id) {
		return new AuthAccount(id, "admin", "管理员", "hash", null, null, 1, "000000", 0);
	}

	@Test
	void rotateHandlesSnowflakeUserIdSerializedAsStringBySafeNumberModule() {
		long snowflakeId = 190011537009000132L;
		when(authAccountPort.findById(snowflakeId)).thenReturn(enabledUser(snowflakeId));
		String refresh = service.issueRefresh(snowflakeId, "000000", "web", "access-0", 7200L);

		AuthTokenSessionService.TokenPair pair = service.rotate(refresh, request);
		assertThat(pair.token()).isEqualTo("access-1");
		assertThat(pair.refreshToken()).isNotBlank().isNotEqualTo(refresh);
	}

	private String issueInitial() {
		return service.issueRefresh(1L, "000000", "web", "access-0", 7200L);
	}

	@Test
	void clampBoundaries() {
		assertThat(AuthTokenSessionService.clampAccessTimeout(null)).isEqualTo(7200L);
		assertThat(AuthTokenSessionService.clampAccessTimeout(30)).isEqualTo(60L);
		assertThat(AuthTokenSessionService.clampAccessTimeout(600)).isEqualTo(600L);
		assertThat(AuthTokenSessionService.clampAccessTimeout(7200)).isEqualTo(7200L);
		assertThat(AuthTokenSessionService.clampAccessTimeout(2592000)).isEqualTo(7200L);
	}

	@Test
	void rotateOnceDeletesOldAndIssuesNewPair() {
		String oldRefresh = issueInitial();
		AuthTokenSessionService.TokenPair pair = service.rotate(oldRefresh, request);

		assertThat(pair.token()).isEqualTo("access-1");
		assertThat(pair.refreshToken()).isNotEqualTo(oldRefresh);
		assertThat(pair.expiresIn()).isEqualTo(7200L);
		// 旧主记录与旧 access 索引已删，新记录与家族索引指向新值，墓碑留存
		assertThat(store).doesNotContainKey(R_PREFIX + oldRefresh);
		assertThat(store).containsKey(R_PREFIX + pair.refreshToken());
		assertThat(store.get(F_PREFIX + familyOf(pair.refreshToken()))).isEqualTo(pair.refreshToken());
		assertThat(store).containsKey(U_PREFIX + oldRefresh);
		stp.verify(() -> StpUtil.logoutByTokenValue("access-0"));
	}

	@Test
	void rotatedNewRefreshCanRotateAgain() {
		String first = issueInitial();
		AuthTokenSessionService.TokenPair second = service.rotate(first, request);
		AuthTokenSessionService.TokenPair third = service.rotate(second.refreshToken(), request);
		assertThat(third.token()).isEqualTo("access-2");
		assertThat(store).containsKey(R_PREFIX + third.refreshToken());
	}

	@Test
	void reuseWithinGraceReturnsSamePair() {
		String oldRefresh = issueInitial();
		AuthTokenSessionService.TokenPair pair = service.rotate(oldRefresh, request);
		graceLoginId.set(1L);

		AuthTokenSessionService.TokenPair again = service.rotate(oldRefresh, request);
		assertThat(again.token()).isEqualTo(pair.token());
		assertThat(again.refreshToken()).isEqualTo(pair.refreshToken());
	}

	@Test
	void reuseBeyondGraceRevokesFamily() throws Exception {
		String oldRefresh = issueInitial();
		AuthTokenSessionService.TokenPair pair = service.rotate(oldRefresh, request);
		// 把墓碑时间回拨到宽限外再重用 → 盗用判定
		ObjectMapper mapper = TestJson.prodObjectMapper();
		@SuppressWarnings("unchecked")
		Map<String, Object> tomb = mapper.readValue(store.get(U_PREFIX + oldRefresh), Map.class);
		Map<String, Object> aged = new LinkedHashMap<>(tomb);
		aged.put("rotatedAt", System.currentTimeMillis() - 120_000L);
		store.put(U_PREFIX + oldRefresh, mapper.writeValueAsString(aged));
		graceLoginId.set(1L);

		assertThatThrownBy(() -> service.rotate(oldRefresh, request))
			.isInstanceOf(ServiceException.class)
			.hasMessage(AuthTokenSessionService.EXPIRED_MESSAGE);
		// 整族撤销：当前新 refresh 记录被删、其 access 被注销
		assertThat(store).doesNotContainKey(R_PREFIX + pair.refreshToken());
		stp.verify(() -> StpUtil.logoutByTokenValue(pair.token()));
	}

	@Test
	void unknownRefreshRejected() {
		assertThatThrownBy(() -> service.rotate("no-such-refresh", request))
			.isInstanceOf(ServiceException.class)
			.hasMessage(AuthTokenSessionService.EXPIRED_MESSAGE);
		assertThatThrownBy(() -> service.rotate(null, request))
			.isInstanceOf(ServiceException.class);
	}

	@Test
	void disabledUserRotateRejectedAndFamilyRevoked() {
		String refresh = issueInitial();
		when(authAccountPort.findById(1L)).thenReturn(
			new AuthAccount(1L, "admin", "管理员", "hash", null, null, 0, "000000", 0));

		assertThatThrownBy(() -> service.rotate(refresh, request))
			.isInstanceOf(ServiceException.class)
			.hasMessage(AuthTokenSessionService.EXPIRED_MESSAGE);
		assertThat(store).doesNotContainKey(R_PREFIX + refresh);
	}

	@Test
	void revokeByAccessTokenCleansRecordsWithoutLogoutCall() {
		String refresh = issueInitial();
		service.revokeByAccessToken("access-0");

		assertThat(store).doesNotContainKey(R_PREFIX + refresh);
		assertThat(store).doesNotContainKey(A_PREFIX + "access-0");
		assertThat(store).values().noneMatch(v -> v.equals(refresh));
		// 监听回收路径禁止反调注销 API（防事件递归）
		stp.verify(() -> StpUtil.logoutByTokenValue(anyString()), never());
	}

	@Test
	void revokeByRefreshDeletesRecordAndLogsOutAccess() {
		String refresh = issueInitial();
		service.revokeByRefresh(refresh);

		assertThat(store).doesNotContainKey(R_PREFIX + refresh);
		stp.verify(() -> StpUtil.logoutByTokenValue("access-0"));
	}

	private String familyOf(String refresh) {
		try {
			@SuppressWarnings("unchecked")
			Map<String, Object> meta = TestJson.prodObjectMapper().readValue(store.get(R_PREFIX + refresh), Map.class);
			return String.valueOf(meta.get("familyId"));
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}
}
