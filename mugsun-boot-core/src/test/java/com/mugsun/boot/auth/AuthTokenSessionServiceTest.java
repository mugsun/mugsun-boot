package com.mugsun.boot.auth;

import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.MugsunApplication;
import com.mugsun.boot.auth.spi.AuthAccount;
import com.mugsun.boot.auth.spi.AuthAccountPort;
import com.mugsun.boot.auth.spi.AuthAccountPort.SessionEpochAdvanced;
import com.mugsun.boot.common.constant.WsConstants;
import com.mugsun.boot.common.tx.JdbcTransactionFixture;
import com.mugsun.boot.security.LoginAuthInterceptor;
import com.mugsun.boot.support.RedisFixture;
import com.mugsun.boot.support.TestJson;
import com.mugsun.boot.tenant.TenantValidator;
import com.mugsun.boot.websocket.RedisWsMessageSender;
import com.mugsun.boot.websocket.WsMessageSender;
import com.mugsun.boot.websocket.WsRedisMessageListener;
import com.mugsun.boot.websocket.WsSessionManager;
import com.mugsun.core.tool.exception.ServiceException;
import com.mugsun.core.web.handler.ErrorLogListener;
import com.mugsun.core.web.handler.GlobalExceptionHandler;
import io.lettuce.core.cluster.SlotHash;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.data.redis.connection.DefaultMessage;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AuthTokenSessionServiceTest {
	private static RedisFixture db;
	private final AuthAccountPort accounts = mock(AuthAccountPort.class);
	private final TenantValidator tenants = mock(TenantValidator.class);
	private final SaAccessSessions access = mock(SaAccessSessions.class);
	private final MockHttpServletRequest request = new MockHttpServletRequest();
	private RefreshFamilyStore store;
	private AuthTokenSessionService service;

	@BeforeAll
	static void prepare() throws Exception {
		db = new RedisFixture();
	}

	@AfterAll
	static void close() {
		if (db != null) db.close();
	}

	@BeforeEach
	void setup() {
		db.redis.delete("mugsun:auth:epoch:{7}");
		db.redis.delete("mugsun:auth:retired:tok-a");
		store = spy(new RefreshFamilyStore(db.redis));
		service = new AuthTokenSessionService(store, accounts, tenants, access);
		when(accounts.findById(anyLong())).thenAnswer(i -> account(i.getArgument(0), 1, 1));
		when(access.remaining(anyString(), anyLong())).thenReturn(42L);
	}

	private AuthAccount account(Long id, int status, long epoch) {
		return new AuthAccount(id, "v1", "v1", null, null, null, status, "s1", 0, epoch);
	}

	private String issue() {
		return service.issueRefresh(7L, "s1", "v1", "tok-a", 7200, 1);
	}

	private static String family(String refresh) {
		return refresh.substring(0, RefreshFamilyStore.FAMILY_LENGTH);
	}

	private void expired(String refresh) {
		assertThatThrownBy(() -> service.rotate(refresh, request)).isInstanceOf(ServiceException.class)
			.hasMessage(AuthTokenSessionService.EXPIRED_MESSAGE);
	}

	@Test
	void clampBoundaries() {
		assertThat(AuthTokenSessionService.clampAccessTimeout(null)).isEqualTo(7200);
		assertThat(AuthTokenSessionService.clampAccessTimeout(-1)).isEqualTo(60);
		assertThat(AuthTokenSessionService.clampAccessTimeout(600)).isEqualTo(600);
		assertThat(AuthTokenSessionService.clampAccessTimeout(7201)).isEqualTo(7200);
	}

	@Test
	void singleSlotRotationKeepsLargeIdentifiersAndReportsActualGraceTtl() {
		long uid = Long.MAX_VALUE;
		String first = service.issueRefresh(uid, "s1", "v1", "tok-a", 7200, 1);
		var keys = RefreshFamilyStore.keys(family(first), first);
		assertThat(keys.stream().map(SlotHash::getSlot).distinct().count()).isOne();
		var pair = service.rotate(first, request);
		assertThat(store.current(family(first), first)).isFalse();
		assertThat(store.lookup(pair.token())).isEqualTo(family(first));
		assertThat(db.redis.getExpire(keys.get(3))).isBetween(1L, 60L);
		var replay = service.rotate(first, request);
		assertThat(replay.token()).isEqualTo(pair.token());
		assertThat(replay.refreshToken()).isEqualTo(pair.refreshToken());
		assertThat(replay.expiresIn()).isEqualTo(42);
		assertThat(service.rotate(pair.refreshToken(), request).token()).isNotEqualTo(pair.token());
		verify(access).logout("tok-a");
	}

	@Test
	void tenConcurrentRotationsOnlyIssueOneAccess() throws Exception {
		String refresh = issue();
		var start = new CountDownLatch(1);
		try (var pool = Executors.newFixedThreadPool(10)) {
			var futures = new ArrayList<java.util.concurrent.Future<String>>();
			for (int n = 0; n < 10; n++) {
				futures.add(pool.submit(() -> {
					start.await();
					try {
						return service.rotate(refresh, request).token();
					} catch (ServiceException busy) {
						return null;
					}
				}));
			}
			start.countDown();
			var results = new ArrayList<String>();
			for (var future : futures) {
				String token = future.get(10, TimeUnit.SECONDS);
				if (token != null) results.add(token);
			}
			assertThat(results).isNotEmpty();
			assertThat(results.stream().distinct().count()).isOne();
		}
		verify(access).login(anyString(), any(), any(), any(), anyLong(), any());
	}

	private enum LogoutBy { REFRESH, ACCESS, FAMILY }

	@ParameterizedTest
	@EnumSource(LogoutBy.class)
	void logoutDuringRotationCancelsReservationAndRetiresCandidate(LogoutBy by) {
		String refresh = issue();
		doAnswer(inv -> {
			switch (by) {
				case ACCESS -> service.revokeByAccessToken("tok-a");
				case FAMILY -> service.revokeFamily(family(refresh));
				case REFRESH -> service.revokeByRefresh(refresh);
			}
			return null;
		}).when(access).login(anyString(), any(), any(), any(), anyLong(), any());
		expired(refresh);
		expired(refresh);
		verify(access).logout(argThat(t -> !"tok-a".equals(t)));
		assertThat(store.families(7L)).doesNotContain(family(refresh));
	}

	@Test
	void failedIssuanceReleasesReservationAndRetiresPartialAccess() {
		String refresh = issue();
		doThrow(new IllegalStateException()).doNothing().when(access)
			.login(anyString(), any(), any(), any(), anyLong(), any());
		assertThatThrownBy(() -> service.rotate(refresh, request)).isInstanceOf(IllegalStateException.class);
		verify(access).logout(argThat(t -> !"tok-a".equals(t)));
		assertThat(service.rotate(refresh, request)).isNotNull();
	}

	@Test
	void commitFailureIsRetryableAndMissingAcknowledgementIsReconciled() {
		String refresh = issue();
		doReturn(false).doAnswer(i -> {
			i.callRealMethod();
			throw new IllegalStateException();
		}).when(store).commit(any(), any(), any(), any(), any());
		expired(refresh);
		var pair = service.rotate(refresh, request);
		assertThat(store.current(family(refresh), pair.refreshToken())).isTrue();
	}

	@Test
	void expiredReservationCannotPublishOverNewOwner() {
		String refresh = issue();
		String id = family(refresh);
		var old = store.reserve(id, refresh, "s1");
		db.redis.delete(RefreshFamilyStore.keys(id, refresh).get(1));
		var next = store.reserve(id, refresh, "v1");
		assertThat(store.commit(id, old, "s1", "v1", "tok-a")).isFalse();
		store.release(id, "s1");
		assertThat(store.commit(id, next, "v1", "v1", "tok-a")).isTrue();
	}

	@Test
	void revocationAfterAccessExpirySurvivesMissingIndexesAndCache() {
		String refresh = issue();
		store.forget("tok-a");
		db.redis.delete("mugsun:auth:user_families:{7}");
		service.revokeBefore(7L, 2);
		expired(refresh);
		verify(access, never()).login(any(), any(), any(), any(), anyLong(), any());
		assertThat(store.current(family(refresh), refresh)).isFalse();
		db.redis.delete("mugsun:auth:epoch:{7}");
		when(accounts.findById(7L)).thenReturn(account(7L, 1, 2));
		assertThat(service.currentEpoch(7L)).isEqualTo(2);
	}

	@Test
	void orderedEpochPublicationKeepsNewerLoginAndRevokesOldFamilies() {
		String refresh = issue();
		service.revokeBefore(7L, 3);
		expired(refresh);
		when(accounts.findById(7L)).thenReturn(account(7L, 1, 3));
		String next = service.issueRefresh(7L, "s1", "v1", "tok-a", 7200, 3);
		service.revokeBefore(7L, 2);
		assertThat(service.currentEpoch(7L)).isEqualTo(3);
		assertThat(service.rotate(next, request)).isNotNull();
	}

	@Test
	void staleDatabaseVersionRejectsGraceEvenWhenCacheIsOld() {
		String refresh = issue();
		var pair = service.rotate(refresh, request);
		when(accounts.findById(7L)).thenReturn(account(7L, 1, 2));
		expired(refresh);
		expired(pair.refreshToken());
		verify(access).logout(pair.token());
	}

	@Test
	void invalidFormatsAndUnknownValuesCannotRevokeFamily() {
		String refresh = issue();
		for (String invalid : List.of("tok-a", "v1:s1", family(refresh) + "v".repeat(48))) {
			expired(invalid);
			service.revokeByRefresh(invalid);
		}
		assertThat(service.rotate(refresh, request)).isNotNull();
	}

	@Test
	void freshTenantAndAccountRevalidationRetireInvalidFamily() {
		String first = issue();
		when(tenants.validateFresh("s1")).thenReturn("v1");
		expired(first);
		verify(access).logout("tok-a");
		when(accounts.findById(7L)).thenReturn(account(7L, 0, 1));
		String second = issue();
		expired(second);
		assertThat(store.current(family(second), second)).isFalse();
	}

	@Test
	void failedRetirementFencesHttpAndLateLogoutLeavesReplacementIntact() throws Exception {
		var first = issue();
		doThrow(new IllegalStateException("v1")).doThrow(new IllegalStateException("v1"))
			.doNothing().when(access).logout("tok-a");
		var next = service.rotate(first, request);
		assertThat(store.lookup("tok-a")).isEqualTo(family(first));
		assertThat(db.redis.getExpire("mugsun:auth:retired:tok-a")).isBetween(1L, AuthTokenSessionService.ACCESS_TIMEOUT_MAX);
		new AuthTokenListener(service, mock(WsMessageSender.class)).doLogout("login", 7L, "tok-a");
		assertThat(store.current(family(first), next.refreshToken())).isTrue();
		try (var stp = mockStatic(StpUtil.class)) {
			stp.when(StpUtil::getTokenValue).thenReturn("tok-a");
			stp.when(StpUtil::getLoginType).thenReturn("login");
			var guard = new LoginAuthInterceptor(false, service);
			var protectedRequest = new MockHttpServletRequest("GET", "/system/user/page");
			var handler = mock(HandlerMethod.class);
			assertThatThrownBy(() -> guard.preHandle(protectedRequest, null, handler))
				.isInstanceOf(NotLoginException.class);
			assertThat(store.lookup("tok-a")).isEqualTo(family(first));
			var mvc = MockMvcBuilders.standaloneSetup(mock(OnlineController.class))
				.addInterceptors(guard)
				.setControllerAdvice(new GlobalExceptionHandler(new StaticListableBeanFactory()
					.getBeanProvider(ErrorLogListener.class))).build();
			mvc.perform(get("/system/online/list")).andExpect(status().isUnauthorized());
			stp.verify(StpUtil::checkLogin, times(2));
			stp.when(StpUtil::getTokenValue).thenReturn(next.token());
			assertThat(guard.preHandle(protectedRequest, null, handler)).isTrue();
		}
		verify(access, times(3)).logout("tok-a");
		assertThat(store.lookup("tok-a")).isNull();
		assertThat(store.current(family(first), next.refreshToken())).isTrue();
	}

	@Test
	void retirementHealsWithoutAnotherHttpRequestAndDoesNotUnindexOnFailure() {
		var first = issue();
		doThrow(new IllegalStateException("v1")).doThrow(new IllegalStateException("v1"))
			.doNothing().when(access).logout("tok-a");
		var next = service.rotate(first, request);
		assertThat(store.retired("tok-a")).isTrue();
		service.retryPendingRetirements();
		assertThat(store.lookup("tok-a")).isEqualTo(family(first));
		service.retryPendingRetirements();
		service.retryPendingRetirements();
		verify(access, times(3)).logout("tok-a");
		assertThat(store.lookup("tok-a")).isNull();
		assertThat(store.current(family(first), next.refreshToken())).isTrue();
	}

	@Test
	void bothMarkerFailuresAndLogoutFailurePreserveOriginalIssuanceError() {
		var primary = new IllegalStateException("v1");
		doThrow(primary).when(store).create(anyString(), anyLong(), any(), any(), any(), anyLong(), anyLong(), any());
		doThrow(new IllegalStateException("s1")).doThrow(new IllegalStateException("s1"))
			.doCallRealMethod().when(store).markRetired("tok-a");
		doThrow(new IllegalStateException("s1")).doNothing().when(access).logout("tok-a");
		assertThatThrownBy(this::issue).isSameAs(primary);
		assertThat(store.lookup("tok-a")).isNotNull();
		service.retryPendingRetirements();
		verify(store, times(3)).markRetired("tok-a");
		assertThat(store.retired("tok-a")).isTrue();
		assertThat(store.lookup("tok-a")).isNull();
	}

	@Test
	void rotationCleanupPreservesLoginFailureWhenRedisIsUnavailable() {
		var first = issue();
		var primary = new IllegalStateException("v1");
		doThrow(primary).when(access).login(any(), any(), any(), any(), anyLong(), any());
		doThrow(new IllegalStateException("s1")).when(store).markRetired(anyString());
		doThrow(new IllegalStateException("s1")).when(access).logout(anyString());
		doThrow(new IllegalStateException("s1")).when(store).release(anyString(), anyString());
		assertThatThrownBy(() -> service.rotate(first, request)).isSameAs(primary);
		verify(store, times(2)).markRetired(anyString());
		assertThat(store.current(family(first), first)).isTrue();
	}

	@Test
	void bootEntryEnablesBothFiveSecondRetries() throws Exception {
		assertThat(MugsunApplication.class.isAnnotationPresent(EnableScheduling.class)).isTrue();
		assertThat(AuthTokenListener.class.getMethod("retryPendingEpochs").getAnnotation(Scheduled.class).fixedDelay())
			.isEqualTo(5000);
		assertThat(AuthTokenSessionService.class.getMethod("retryPendingRetirements").getAnnotation(Scheduled.class).fixedDelay())
			.isEqualTo(5000);
	}

	@Test
	void epochCacheHasBoundedLifetimeAndBothRedisFailuresFallBackToDatabase() {
		String key = "mugsun:auth:epoch:{7}";
		assertThat(service.currentEpoch(7L)).isOne();
		assertThat(db.redis.getExpire(key)).isBetween(1L, 30L);
		db.redis.expire(key, java.time.Duration.ofDays(30));
		assertThat(service.currentEpoch(7L)).isOne();
		assertThat(db.redis.getExpire(key)).isBetween(1L, 30L);
		when(accounts.findById(7L)).thenReturn(account(7L, 1, 2));
		doThrow(new IllegalStateException("v1")).doReturn(null).when(store).cachedEpoch(7L);
		doThrow(new IllegalStateException("v1")).when(store).publish(7L, 2L);
		assertThat(service.currentEpoch(7L)).isEqualTo(2);
		assertThat(service.currentEpoch(7L)).isEqualTo(2);
	}

	@Test
	void epochRetryReachesRemoteReplicaAndPreservesNewSocket() throws Exception {
		try (var sql = new JdbcTransactionFixture(); var stp = mockStatic(StpUtil.class)) {
			useDatabaseEpoch(sql);
			var first = issue();
			var remoteStore = spy(new RefreshFamilyStore(db.redis));
			var remote = new AuthTokenSessionService(remoteStore, accounts, tenants, access);
			var json = TestJson.prodJsonMapper();
			var manager = new WsSessionManager(json, remote);
			var stale = socket("s1", 1L);
			manager.add(stale);
			var subscriber = new WsRedisMessageListener(json, manager);
			var transport = mock(StringRedisTemplate.class);
			when(transport.convertAndSend(eq(WsConstants.REDIS_CHANNEL), anyString()))
				.thenThrow(new IllegalStateException("s1")).thenAnswer(inv -> {
					String body = inv.getArgument(1);
					subscriber.onMessage(new DefaultMessage(new byte[0], body.getBytes(StandardCharsets.UTF_8)), null);
					return 1L;
				});
			var sender = spy(new RedisWsMessageSender(transport, json));
			var listener = new AuthTokenListener(service, sender);
			doThrow(new IllegalStateException("s1")).doCallRealMethod().when(store).publish(7L, 2L);
			sql.jdbc.update("update sys_user set session_epoch=2 where id=7");
			listener.onEpochAdvanced(new SessionEpochAdvanced(7L, 2L, false));
			assertThat(store.cachedEpoch(7L)).isOne();
			verify(stale, never()).close(any());
			// 远端在 Redis 不可用时回源数据库，允许新版本接入。
			doThrow(new IllegalStateException("s1")).doCallRealMethod().when(remoteStore).cachedEpoch(7L);
			var fresh = socket("s2", 2L);
			manager.add(fresh);
			listener.retryPendingEpochs();
			listener.retryPendingEpochs();
			verify(sender, times(2)).closeBeforeEpoch(eq(7L), eq(2L), anyString());
			assertThat(remote.currentEpoch(7L)).isEqualTo(2);
			assertThat(store.current(family(first), first)).isFalse();
			verify(stale).close(CloseStatus.NORMAL);
			manager.pong("s2");
			verify(fresh).sendMessage(any());
			verify(fresh, never()).close(any());
			stp.verify(() -> StpUtil.kickout(7L));
		}
	}

	@Test
	void remotePongReloadsCommittedEpochAfterCacheExpiresWithoutBroadcast() throws Exception {
		try (var sql = new JdbcTransactionFixture(); var stp = mockStatic(StpUtil.class)) {
			useDatabaseEpoch(sql);
			var remote = new AuthTokenSessionService(new RefreshFamilyStore(db.redis), accounts, tenants, access);
			var manager = new WsSessionManager(TestJson.prodJsonMapper(), remote);
			var stale = socket("s1", 1L);
			manager.add(stale);
			var sender = mock(WsMessageSender.EpochAware.class);
			doThrow(new IllegalStateException("s1")).when(sender).closeBeforeEpoch(eq(7L), eq(2L), anyString());
			doThrow(new IllegalStateException("s1")).when(store).publish(7L, 2L);
			sql.jdbc.update("update sys_user set session_epoch=2 where id=7");
			new AuthTokenListener(service, sender).onEpochAdvanced(new SessionEpochAdvanced(7L, 2L, false));
			String key = "mugsun:auth:epoch:{7}";
			assertThat(db.redis.getExpire(key)).isBetween(1L, 30L);
			manager.pong("s1");
			verify(stale, never()).close(any());
			// 加速真实 Redis 的过期，无广播、无源端定时重试。
			db.redis.expire(key, Duration.ZERO);
			manager.pong("s1");
			verify(stale).close(CloseStatus.NORMAL);
			assertThat(store.cachedEpoch(7L)).isEqualTo(2);
		}
	}

	private void useDatabaseEpoch(JdbcTransactionFixture sql) {
		sql.jdbc.execute("create table sys_user(id bigint primary key, session_epoch bigint not null)");
		sql.jdbc.update("insert into sys_user values (7,1)");
		when(accounts.findById(7L)).thenAnswer(inv -> account(7L, 1,
			sql.jdbc.queryForObject("select session_epoch from sys_user where id=7", Long.class)));
	}

	private WebSocketSession socket(String id, long epoch) {
		var socket = mock(WebSocketSession.class);
		when(socket.getId()).thenReturn(id);
		when(socket.isOpen()).thenReturn(true);
		when(socket.getAttributes()).thenReturn(Map.of(WsConstants.ATTR_USER_ID, 7L, WsConstants.ATTR_SESSION_EPOCH, epoch));
		return socket;
	}

	@Test
	void retriesHighestFailedEpochThenRetriesFailedCloseWithoutGlobalKickout() {
		var first = issue();
		var ws = mock(WsMessageSender.class);
		var listener = new AuthTokenListener(service, ws);
		doThrow(new IllegalStateException("v1")).doThrow(new IllegalStateException("v1"))
			.doCallRealMethod().when(store).publish(eq(7L), anyLong());
		try (var stp = mockStatic(StpUtil.class)) {
			listener.onEpochAdvanced(new SessionEpochAdvanced(7L, 3, false));
			listener.onEpochAdvanced(new SessionEpochAdvanced(7L, 2, false));
			assertThat(store.current(family(first), first)).isTrue();
			doThrow(new IllegalStateException("v1")).doNothing().when(ws).closeUser(eq(7L), isNull(), anyString());
			listener.retryPendingEpochs();
			assertThat(store.current(family(first), first)).isFalse();
			assertThat(service.currentEpoch(7L)).isEqualTo(3);
			listener.retryPendingEpochs();
			listener.retryPendingEpochs();
			verify(ws, times(4)).closeUser(eq(7L), isNull(), anyString());
			stp.verify(() -> StpUtil.kickout(7L), times(2));
		}
	}

	@Test
	void rotationListenerCannotRevokeItsReplacementButExplicitLogoutCan() {
		String refresh = issue();
		doAnswer(i -> {
			service.revokeByAccessToken("tok-a");
			return null;
		}).when(access).logout("tok-a");
		var pair = service.rotate(refresh, request);
		assertThat(store.current(family(refresh), pair.refreshToken())).isTrue();
		service.revokeByRefresh(refresh);
		expired(pair.refreshToken());
		expired(refresh);
		verify(access).logout(pair.token());
	}

	@Test
	void accessLogoutDoesNotLogoutAgain() {
		String refresh = issue();
		service.revokeByAccessToken("tok-a");
		expired(refresh);
		verify(access, never()).logout("tok-a");
	}

	@Test
	void expiredGraceOrInactiveAccessRetiresCurrentPair() {
		String first = issue();
		var pair = service.rotate(first, request);
		db.redis.delete(RefreshFamilyStore.keys(family(first), first).get(3));
		expired(first);
		expired(pair.refreshToken());
		verify(access).logout(pair.token());
		String second = issue();
		var next = service.rotate(second, request);
		when(access.remaining(next.token(), 7L)).thenReturn(0L);
		expired(second);
		expired(next.refreshToken());
	}
}
