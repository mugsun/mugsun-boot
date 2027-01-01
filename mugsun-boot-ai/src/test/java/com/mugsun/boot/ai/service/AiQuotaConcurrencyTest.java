package com.mugsun.boot.ai.service;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.ai.AiConstants;
import com.mugsun.boot.ai.AiModuleService;
import com.mugsun.boot.ai.controller.AiGenController;
import com.mugsun.boot.ai.controller.AiOpenApiController;
import com.mugsun.boot.ai.entity.AiBill;
import com.mugsun.boot.ai.entity.AiMessage;
import com.mugsun.boot.ai.entity.AiModel;
import com.mugsun.boot.ai.entity.AiQuotaReservation;
import com.mugsun.boot.ai.entity.AiSecret;
import com.mugsun.boot.ai.mapper.AiBillMapper;
import com.mugsun.boot.ai.mapper.AiMessageMapper;
import com.mugsun.boot.ai.mapper.AiQuotaMapper;
import com.mugsun.boot.ai.mapper.AiQuotaReservationMapper;
import com.mugsun.boot.ai.mapper.AiSessionMapper;
import com.mugsun.boot.ai.support.AiLlmClient;
import com.mugsun.boot.ai.support.OpenApiGate;
import com.mugsun.boot.cache.ReplicaInvalidations;
import com.mugsun.boot.common.tx.JdbcTransactionFixture;
import com.mugsun.boot.db.H2Flyway;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.lock.template.LockHandle;
import com.mugsun.core.lock.template.LockTemplate;
import com.mugsun.core.tool.exception.ServiceException;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.AdditionalAnswers;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.function.IntPredicate;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AiQuotaConcurrencyTest {
	private JdbcTransactionFixture db;
	private JdbcTemplate jdbc;
	private AiQuotaMapper quotaMapper;
	private AiQuotaReservationMapper reservations;
	private AiBillMapper bills;
	private AiMessageMapper messages;
	private AiSessionMapper sessions;
	private AiQuotaBizService quotas;
	private AiSettlementService settlement;

	@BeforeAll
	void migrate(@TempDir Path temp) throws Exception {
		db = new JdbcTransactionFixture();
		jdbc = db.jdbc;
		var flyway = H2Flyway.migrations(jdbc.getDataSource(), temp, "21");
		flyway.migrate();
		flyway.validate();
		assertThat(flyway.info().applied()).extracting(m -> m.getVersion().toString())
			.containsExactly("1", "17", "18", "19", "20", "21");
		quotaMapper = db.mapper(AiQuotaMapper.class);
		reservations = db.mapper(AiQuotaReservationMapper.class);
		bills = db.mapper(AiBillMapper.class);
		messages = db.mapper(AiMessageMapper.class);
		sessions = db.mapper(AiSessionMapper.class);
		quotas = db.transactional(new AiQuotaBizService(mock(AiModuleService.class), quotaMapper, reservations));
		settlement = db.transactional(new AiSettlementService(quotas, bills, messages, sessions));
	}

	@AfterAll
	void shutdown() {
		db.close();
	}

	@BeforeEach
	void clean() {
		for (String table : new String[]{"ai_quota_reservation", "ai_quota", "ai_bill", "ai_message", "ai_session"}) {
			jdbc.update("delete from " + table);
		}
		jdbc.update("insert into ai_session(id,tenant_id,user_id) values (1,'s1',1)");
		jdbc.update("insert into ai_message(id,session_id,tenant_id,role,status) values (1,1,'s1','assistant','done')");
	}

	private void quota(long id, String period, long tokens, String amount, String action) {
		jdbc.update("insert into ai_quota(id,tenant_id,period,token_limit,amount_limit,over_action) values (?,'s1',?,?,?,?)",
			id, period, tokens, new BigDecimal(amount), action);
	}

	private long count(String sql) {
		return jdbc.queryForObject(sql, Long.class);
	}

	private BigDecimal money(String sql) {
		return jdbc.queryForObject(sql, BigDecimal.class);
	}

	private AiBill bill(String rid, int tokens, String amount) {
		var bill = new AiBill();
		bill.sanitizeForInsert();
		bill.setTenantId("s1");
		bill.setRequestId(rid);
		bill.setTotalTokens(tokens);
		bill.setAmount(new BigDecimal(amount));
		bill.setCallTime(LocalDateTime.now());
		bill.setSessionId(1L);
		return bill;
	}

	private int race(int calls, IntPredicate task) throws Exception {
		var start = new CountDownLatch(1);
		var results = new ArrayList<Future<Boolean>>();
		try (var pool = Executors.newFixedThreadPool(Math.min(calls, 16))) {
			for (int i = 0; i < calls; i++) {
				int index = i;
				results.add(pool.submit(() -> {
					start.await();
					return task.test(index);
				}));
			}
			start.countDown();
			int successes = 0;
			for (var result : results) {
				if (result.get(30, TimeUnit.SECONDS)) {
					successes++;
				}
			}
			return successes;
		}
	}

	@Test
	void concurrentMicroChargesMatchLedgerAndSession() throws Exception {
		quota(1, "day", 1000, "1", "reject");
		assertThat(race(1000, i -> settlement.settle(bill("s" + i, 1, "0.001000"), null, 2))).isEqualTo(1000);
		assertThat(money("select used_amount from ai_quota")).isEqualTo(new BigDecimal("1.000000"));
		assertThat(money("select sum(amount) from ai_bill")).isEqualTo(new BigDecimal("1.000000"));
		assertThat(count("select used_tokens from ai_quota")).isEqualTo(1000);
		assertThat(count("select total_tokens from ai_session")).isEqualTo(1000);
		assertThat(count("select message_count from ai_session")).isEqualTo(2000);
	}

	@ParameterizedTest
	@CsvSource({"reject,8,10,4", "block,100,1.00,4", "reject,9,0.99,3", "warn,1,0.01,12", "reject,0,-1,12"})
	void concurrentReservationsEnforceBothWindowsBeforeCall(String action, long tokens, String limit, int expected)
			throws Exception {
		quota(1, "month", 100, "10", "reject");
		quota(2, "day", tokens, limit, action);
		var upstream = new java.util.concurrent.atomic.AtomicInteger();
		assertThat(race(12, i -> {
			try {
				quotas.reserve("s1", "s" + i, 2, new BigDecimal("0.25"));
				upstream.incrementAndGet();
				return true;
			} catch (ServiceException ex) {
				assertThat(ex).hasMessage(AiConstants.MSG_QUOTA_EXCEEDED);
				return false;
			}
		})).isEqualTo(expected);
		assertThat(upstream.get()).isEqualTo(expected);
		assertThat(count("select count(*) from ai_quota_reservation")).isEqualTo(expected);
		assertThat(jdbc.queryForList("select used_tokens from ai_quota", Long.class)).containsExactly(2L * expected, 2L * expected);
		assertThat(money("select sum(used_amount) from ai_quota"))
			.isEqualByComparingTo(new BigDecimal("0.50").multiply(BigDecimal.valueOf(expected)));
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void simultaneousReplaysSettleExactlyOnce(boolean reserved) throws Exception {
		quota(1, "month", 1000, "1", "reject");
		if (reserved) {
			quotas.reserve("s1", "v1", 10, new BigDecimal("0.10"));
		}
		assertThat(race(100, i -> settlement.settle(bill("v1", 5, "0.05"), null, 2))).isOne();
		assertThat(count("select count(*) from ai_bill")).isOne();
		assertThat(count("select used_tokens from ai_quota")).isEqualTo(5);
		assertThat(money("select used_amount from ai_quota")).isEqualByComparingTo("0.05");
		assertThat(count("select total_tokens from ai_session")).isEqualTo(5);
		assertThat(count("select message_count from ai_session")).isEqualTo(2);
	}

	@Test
	void settleOverEstimateAndReleaseOrExpireOnlyOnce() {
		quota(1, "day", 100, "1", "reject");
		for (String rid : new String[]{"s1", "s2", "s3"}) {
			quotas.reserve("s1", rid, 10, new BigDecimal("0.1"));
		}
		assertThat(settlement.settle(bill("s1", 15, "0.123456"), null, 0)).isTrue();
		quotas.release("s1", "s1");
		quotas.release("s1", "s2");
		quotas.release("s1", "s2");
		jdbc.update("update ai_quota_reservation set expire_at=? where request_id='s3'", LocalDateTime.now().minusMinutes(1));
		var job = new AiQuotaReservationSweeperJob(reservations, quotas, settlement);
		job.sweep();
		job.sweep();
		assertThat(settlement.settle(bill("s3", 20, "1"), null, 0)).isFalse();
		assertThat(jdbc.queryForList("select reservation_status from ai_quota_reservation order by request_id", String.class))
			.containsExactly("SETTLED", "RELEASED", "EXPIRED");
		assertThat(count("select used_tokens from ai_quota")).isEqualTo(15);
		assertThat(money("select used_amount from ai_quota")).isEqualByComparingTo("0.123456");
	}

	@ParameterizedTest
	@CsvSource({"SETTLED,true", "SETTLED,false", "RELEASED,true", "RELEASED,false", "EXPIRED,true", "EXPIRED,false"})
	void rolloverKeepsNewDayAndAdjustsOnlyTheOriginalMonth(String state, boolean scheduled) {
		quota(10, "day", 100, "1", "reject");
		quota(2, "month", 100, "1", "reject");
		quotas.reserve("s1", "v1", 10, new BigDecimal("0.1"));
		// 同时移动日配额及预留中的日截止时间，模拟已跨过午夜，月窗口不变。
		var prior = LocalDateTime.now().toLocalDate().atStartOfDay();
		var saved = jdbc.queryForObject("select quota_ids from ai_quota_reservation", String.class);
		assertThat(saved).startsWith("2@").contains(",10@");
		jdbc.update("update ai_quota_reservation set quota_ids=?, expire_at=?",
			saved.substring(0, saved.indexOf(",10@")) + ",10@" + prior, prior);
		jdbc.update("update ai_quota set reset_time=? where id=10", prior);
		if (scheduled) {
			var lock = mock(LockTemplate.class);
			when(lock.tryLock(anyString())).thenReturn(Optional.of(mock(LockHandle.class)));
			new AiQuotaResetJob(quotaMapper, lock).reset();
			assertThat(count("select used_tokens from ai_quota where id=10")).isZero();
		}
		quotas.consume("s1", 4, new BigDecimal("0.00123"));
		boolean settled = state.equals("SETTLED");
		if (settled) {
			assertThat(settlement.settle(bill("v1", 5, "0.05"), null, 0)).isTrue();
		} else if (state.equals("RELEASED")) {
			quotas.release("s1", "v1");
		}
		new AiQuotaReservationSweeperJob(reservations, quotas, settlement).sweep();
		quotas.release("s1", "v1");
		assertThat(settlement.settle(bill("v1", 10, "0.1"), null, 0)).isFalse();
		assertThat(jdbc.queryForObject("select reservation_status from ai_quota_reservation", String.class)).isEqualTo(state);
		assertThat(count("select count(*) from ai_bill")).isEqualTo(settled ? 1 : 0);
		assertThat(count("select used_tokens from ai_quota where id=10")).isEqualTo(4);
		assertThat(money("select used_amount from ai_quota where id=10")).isEqualByComparingTo("0.001230");
		assertThat(count("select used_tokens from ai_quota where id=2")).isEqualTo(settled ? 9 : 4);
		assertThat(money("select used_amount from ai_quota where id=2"))
			.isEqualByComparingTo(settled ? "0.051230" : "0.001230");
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void ledgerAlwaysPrecedesQuotaLocksAndAdjustmentsUseAscendingNumericIds(boolean settle) {
		quota(10, "month", 100, "1", "reject");
		quota(2, "day", 100, "1", "reject");
		// 让两个窗口进入稳定期，记录在真实数据库上取得写锁的顺序。
		quotas.consume("s1", 1);
		jdbc.execute("create trigger trace_ledger after insert on ai_quota_reservation for each row call \""
			+ WriteOrder.class.getName() + "\"");
		jdbc.execute("create trigger trace_quota after update on ai_quota for each row call \""
			+ WriteOrder.class.getName() + "\"");
		try {
			quotas.reserve("s1", "v1", 10, new BigDecimal("0.1"));
			assertThat(WriteOrder.events.get()).containsExactly("ledger", "2", "10");
			WriteOrder.events.get().clear();
			String[] ids = jdbc.queryForObject("select quota_ids from ai_quota_reservation", String.class).split(",");
			jdbc.update("update ai_quota_reservation set quota_ids=?", ids[1] + "," + ids[0]);
			if (settle) {
				assertThat(settlement.settle(bill("v1", 5, "0.05"), null, 0)).isTrue();
			} else {
				quotas.release("s1", "v1");
			}
			assertThat(WriteOrder.events.get()).containsExactly("2", "10");
		} finally {
			WriteOrder.events.remove();
			jdbc.execute("drop trigger trace_ledger");
			jdbc.execute("drop trigger trace_quota");
		}
	}

	public static class WriteOrder implements org.h2.api.Trigger {
		static final ThreadLocal<List<String>> events = ThreadLocal.withInitial(ArrayList::new);

		@Override
		public void fire(java.sql.Connection connection, Object[] before, Object[] after) {
			events.get().add(before == null ? "ledger" : after[0].toString());
		}
	}

	@Test
	void concurrentStopAndFinishShareOneGenerationAndOneCharge() throws Exception {
		quota(1, "day", 100, "1", "reject");
		var reply = claim(1, "s1");
		quotas.reserve("s1", "s1", 10, new BigDecimal("0.1"));
		var canceled = new java.util.concurrent.atomic.AtomicBoolean();
		assertThat(race(12, i -> {
			if (i == 0) {
				canceled.set(messages.requestCancel(reply) == 1);
				return false;
			}
			var bill = bill("s1", 3, "0.003");
			bill.setMessageId(reply.getId());
			return settlement.settle(bill, reply, 2);
		})).isOne();
		assertThat(jdbc.queryForObject("select status from ai_message", String.class))
			.isEqualTo(canceled.get() ? "canceled" : "done");
		assertThat(count("select count(*) from ai_bill")).isOne();
		assertThat(count("select used_tokens from ai_quota")).isEqualTo(3);
		assertThat(money("select used_amount from ai_quota")).isEqualByComparingTo("0.003");
		assertThat(count("select message_count from ai_session")).isEqualTo(2);
		assertThat(count("select total_tokens from ai_session")).isEqualTo(3);
		assertThat(messages.requestCancel(reply)).isZero();
		assertThat(messages.finishGeneration(reply)).isZero();
	}

	@Test
	void staleSettlementBillsOnceWithoutReplacingTheNewReply() {
		quota(1, "month", 100, "1", "reject");
		quotas.reserve("s1", "s1", 10, new BigDecimal("0.1"));
		var old = claim(1, "s1");
		var current = claim(2, "v1");
		assertThat(messages.finishGeneration(current)).isOne();
		var bill = bill("s1", 3, "0.003");
		bill.setMessageId(old.getId());
		assertThat(settlement.settle(bill, old, 2)).isTrue();
		assertThat(settlement.settle(bill, old, 2)).isFalse();
		assertThat(messages.requestCancel(old)).isZero();
		assertThat(jdbc.queryForObject("select content from ai_message", String.class)).isEqualTo("v1");
		assertThat(count("select generation_version from ai_message")).isEqualTo(3);
		assertThat(count("select count(*) from ai_bill")).isOne();
		assertThat(count("select message_count from ai_session")).isZero();
		assertThat(count("select total_tokens from ai_session")).isEqualTo(3);
	}

	@Test
	void rejectedGeneratorNeverInvokesUpstream() {
		quota(1, "month", 100, "10", "reject");
		var llm = mock(AiLlmClient.class);
		var gen = new AiGenController(mock(AiModuleService.class), models(), llm, new ObjectMapper(), quotas, settlement);
		try (var login = mockStatic(StpUtil.class)) {
			login.when(StpUtil::getLoginIdAsLong).thenReturn(1L);
			assertThatThrownBy(() -> TenantContext.execute("s1", () -> gen.stream("article", Map.of("prompt", "v1"))))
				.isInstanceOf(ServiceException.class).hasMessage(AiConstants.MSG_QUOTA_EXCEEDED);
		}
		verifyNoInteractions(llm);
		assertThat(count("select count(*) from ai_quota_reservation")).isZero();
	}

	@Test
	void lostNotificationIsRecoveredByMarkerAndScopedToTenant() {
		var redis = mock(StringRedisTemplate.class);
		var registry = new AiStreamCancellation(ReplicaInvalidations.local(), Optional.of(redis), false);
		var first = registry.register("s1", "tok-a");
		var second = registry.register("v1", "tok-a");
		when(redis.hasKey("mugsun:ai:cancel:{tok-a}:s1")).thenReturn(true);
		registry.poll();
		assertThat(first.canceled()).isTrue();
		assertThat(second.canceled()).isFalse();
		registry.remove("s1", "tok-a", first);
		assertThat(registry.register("s1", "tok-a").canceled()).isTrue();
	}

	@Test
	void sixDecimalPriceRoundsOnceAfterAddingInputAndOutput() {
		var model = new AiModel();
		model.setPriceInput(new BigDecimal("0.0004"));
		model.setPriceOutput(new BigDecimal("0.0004"));
		assertThat(AiUsage.estimate(model, java.util.List.of(Map.of("content", "v1")), 1).amount())
			.isEqualTo(new BigDecimal("0.000001"));
	}

	@Test
	void lockedAndLazyResetAdvanceOnce() {
		quota(1, "day", 10, "1", "reject");
		quota(2, "month", 10, "1", "reject");
		var lock = mock(LockTemplate.class);
		var handle = mock(LockHandle.class);
		when(lock.tryLock(anyString())).thenReturn(Optional.empty(), Optional.of(handle));
		var job = new AiQuotaResetJob(quotaMapper, lock);
		jdbc.update("update ai_quota set used_tokens=10, used_amount=1, reset_time=?", LocalDateTime.now().minusDays(1));
		job.reset();
		assertThat(count("select sum(used_tokens) from ai_quota")).isEqualTo(20);
		job.reset();
		verify(handle).close();
		assertThat(count("select sum(used_tokens) from ai_quota")).isZero();
		assertThat(money("select sum(used_amount) from ai_quota")).isZero();
		jdbc.update("update ai_quota set used_tokens=10,reset_time=?", LocalDateTime.now().minusDays(1));
		quotas.reserve("s1", "s1", 3, new BigDecimal("0.1"));
		quotas.consume("s1", 2);
		assertThat(count("select sum(used_tokens) from ai_quota where reset_time > current_timestamp")).isEqualTo(10);
	}

	private AiMessage claim(long version, String rid) {
		var msg = new AiMessage();
		msg.setId(1L);
		msg.setTenantId("s1");
		msg.setSessionId(1L);
		msg.setGenerationVersion(version);
		msg.setRequestId(rid);
		assertThat(messages.claimGeneration(msg)).isOne();
		msg.setGenerationVersion(version + 1);
		msg.setOwnerRequestId(rid);
		msg.setContent(rid);
		msg.setStatus("done");
		return msg;
	}

	@Test
	void slowOwnerCannotFinishOrCancelAnotherGeneration() throws Exception {
		var old = claim(1, "s1");
		try (var pool = Executors.newSingleThreadExecutor()) {
			var newer = pool.submit(() -> claim(2, "s2")).get();
			assertThat(messages.finishGeneration(old)).isZero();
			assertThat(messages.requestCancel(old)).isZero();
			assertThat(messages.requestCancel(newer)).isOne();
			assertThat(messages.finishGeneration(newer)).isOne();
			old.setStatus("failed");
			assertThat(messages.finishGeneration(old)).isZero();
			assertThat(jdbc.queryForObject("select status from ai_message", String.class)).isEqualTo("canceled");
			assertThat(jdbc.queryForObject("select content from ai_message", String.class)).isEqualTo("s2");
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {"claim", "quota", "bill", "reply", "session"})
	void failureAfterEachWriteRollsBackEntireSettlement(String point) {
		quota(1, "day", 100, "1", "reject");
		quotas.reserve("s1", "s1", 10, new BigDecimal("0.1"));
		var msg = claim(1, "s1");
		var bill = bill("s1", 5, "0.05");
		bill.setMessageId(1L);
		// 每一处均先让真实 SQL 成功，再由数据库触发器抛错。
		String table = switch (point) {
			case "claim" -> "ai_quota_reservation";
			case "quota" -> "ai_quota";
			case "bill" -> "ai_bill";
			case "reply" -> "ai_message";
			default -> "ai_session";
		};
		jdbc.execute("create trigger fault after insert, update on " + table
			+ " for each row call \"" + FailWrite.class.getName() + "\"");
		try {
			assertThatThrownBy(() -> settlement.settle(bill, msg, 2)).hasRootCauseMessage("v1");
		} finally {
			jdbc.execute("drop trigger fault");
		}
		assertThat(count("select count(*) from ai_quota_reservation where reservation_status='RESERVED'")).isOne();
		assertThat(count("select used_tokens from ai_quota")).isEqualTo(10);
		assertThat(money("select used_amount from ai_quota")).isEqualByComparingTo("0.1");
		assertThat(count("select count(*) from ai_bill")).isZero();
		assertThat(count("select total_tokens + message_count from ai_session")).isZero();
		assertThat(jdbc.queryForObject("select status from ai_message", String.class)).isEqualTo("streaming");
	}

	private AiModelBizService models() {
		AiModel model = new AiModel();
		model.setId(1L);
		model.setModelType("chat");
		model.setActivateFlag(AiConstants.FLAG_YES);
		model.setPriceInput(BigDecimal.ONE);
		model.setPriceOutput(new BigDecimal("2"));
		var models = mock(AiModelBizService.class);
		when(models.requireDefaultChat()).thenReturn(model);
		return models;
	}

	@ParameterizedTest
	@CsvSource({"chat,ai_bill", "chat,ai_session", "generator,ai_bill", "openapi,ai_bill"})
	void providerOutputSurvivesRollbackAndExpiryAndReplaysOnce(String caller, String table) throws Exception {
		quota(1, "month", 5000, "10", "reject");
		var observed = mock(AiQuotaBizService.class, AdditionalAnswers.delegatesTo(quotas));
		var llm = mock(AiLlmClient.class);
		when(llm.reservedStream(any(), any(), anyInt())).thenReturn(Flux.just("v1"));
		when(llm.extractDeltaContent("v1")).thenReturn("v1");
		when(llm.extractUsage("v1")).thenReturn(new int[]{2, 1, 3});
		boolean isChat = caller.equals("chat");
		jdbc.execute("create trigger fault after insert, update on " + table
			+ " for each row call \"" + FailWrite.class.getName() + "\"");
		var job = new AiQuotaReservationSweeperJob(reservations, quotas, settlement);
		try (var login = mockStatic(StpUtil.class); var emitters = mockConstruction(SseEmitter.class)) {
			login.when(StpUtil::getLoginIdAsLong).thenReturn(1L);
			switch (caller) {
				case "chat" -> {
					var cancel = new AiStreamCancellation(ReplicaInvalidations.local(), Optional.empty(), true);
					var chat = chat(cancel, llm, observed);
					TenantContext.execute("s1", () -> chat.stream(1L, null, "v1", "tok-a-v1"));
				}
				case "generator" -> {
					var gen = new AiGenController(mock(AiModuleService.class), models(), llm, new ObjectMapper(), observed, settlement);
					TenantContext.execute("s1", () -> gen.stream("article", Map.of("prompt", "v1")));
				}
				default -> {
					var json = new ObjectMapper();
					when(llm.reservedChat(any(), any(), anyInt())).thenReturn(json.readTree("""
						{"choices":[{"message":{"content":"v1"}}],"usage":{"prompt_tokens":2,"completion_tokens":1}}
						"""));
					var secrets = mock(AiSecretBizService.class);
					var secret = new AiSecret();
					secret.setTenantId("s1");
					when(secrets.authenticate(any())).thenReturn(secret);
					var api = new AiOpenApiController(secrets, models(), observed, settlement, llm, json, mock(OpenApiGate.class));
					assertThatThrownBy(() -> api.chatCompletions(new MockHttpServletRequest(), """
						{"messages":[{"content":"v1"}]}
						""")).isInstanceOf(ServiceException.class);
				}
			}
			awaitState("PENDING_SETTLE");
			if (!caller.equals("openapi")) {
				verify(emitters.constructed().getFirst(), timeout(5000)).complete();
			}
			verify(observed, never()).release(any(), any());
			jdbc.update("update ai_quota_reservation set expire_at=?", LocalDateTime.now().minusMinutes(1));
			// 故障仍在，真实清扫不能因对账再次回滚而退还预扣。
			job.sweep();
			assertThat(count("select count(*) from ai_quota_reservation where reservation_status='PENDING_SETTLE'")).isOne();
		} finally {
			jdbc.execute("drop trigger fault");
		}
		var row = reservations.selectOneByQuery(com.mybatisflex.core.query.QueryWrapper.create().eq("tenant_id", "s1"));
		assertThat(row.getActualTokens()).isEqualTo(3);
		assertThat(row.getActualAmount()).isEqualByComparingTo("0.004");
		assertThat(row.getSettlementPayload()).isNotBlank();
		quotas.expire(row);
		assertThat(count("select used_tokens from ai_quota")).isEqualTo(row.getEstimatedTokens());
		assertThat(money("select used_amount from ai_quota")).isEqualByComparingTo(row.getEstimatedAmount());
		assertThat(count("select count(*) from ai_bill")).isZero();
		if (isChat) {
			assertThat(count("select count(*) from ai_message where status='streaming'")).isOne();
		}
		job.sweep();
		assertThat(count("select count(*) from ai_bill")).isOne();
		assertThat(count("select used_tokens from ai_quota")).isEqualTo(3);
		assertThat(money("select used_amount from ai_quota")).isEqualByComparingTo("0.004");
		job.sweep();
		assertThat(settlement.reconcilePending(row)).isFalse();
		assertThat(count("select count(*) from ai_quota_reservation where reservation_status='SETTLED' and settlement_payload is null")).isOne();
		assertThat(count("select used_tokens from ai_quota")).isEqualTo(3);
		assertThat(money("select used_amount from ai_quota")).isEqualByComparingTo("0.004");
		assertThat(count("select count(*) from ai_bill where total_tokens=3")).isOne();
		if (isChat) {
			assertThat(count("select total_tokens from ai_message where content='v1' and role='assistant'")).isEqualTo(3);
			assertThat(money("select amount from ai_message where content='v1' and role='assistant'"))
				.isEqualByComparingTo("0.004");
			assertThat(count("select message_count from ai_session")).isEqualTo(2);
			assertThat(count("select total_tokens from ai_session")).isEqualTo(3);
		}
	}

	@Test
	void partialStreamFailureStillBillsDeliveredUsage() throws Exception {
		quota(1, "day", 5000, "10", "reject");
		var llm = mock(AiLlmClient.class);
		when(llm.reservedStream(any(), any(), anyInt()))
			.thenReturn(Flux.just("v1").concatWith(Flux.error(new IllegalStateException("v1"))));
		when(llm.extractDeltaContent("v1")).thenReturn("v1");
		when(llm.extractUsage("v1")).thenReturn(new int[]{2, 1, 3});
		var cancel = new AiStreamCancellation(ReplicaInvalidations.local(), Optional.empty(), true);
		try (var login = mockStatic(StpUtil.class)) {
			login.when(StpUtil::getLoginIdAsLong).thenReturn(1L);
			var chat = chat(cancel, llm);
			TenantContext.execute("s1", () -> chat.stream(1L, null, "v1", "tok-a-v1"));
			awaitState("SETTLED");
			assertThat(count("select total_tokens from ai_message where status='failed'")).isEqualTo(3);
			assertThat(count("select used_tokens from ai_quota")).isEqualTo(3);
			assertThat(money("select amount from ai_bill")).isEqualByComparingTo("0.004");
		}
	}

	@Test
	void pendingWriteFailureNeverReleasesOrClearsUsage() {
		var ledger = mock(AiQuotaBizService.class);
		var writer = mock(AiSettlementService.class);
		var bill = bill("v1", 3, "0.03");
		var reply = claim(1, "v1");
		reply.setTotalTokens(3);
		reply.setAmount(bill.getAmount());
		when(writer.settle(bill, reply, 2)).thenThrow(new IllegalStateException("v1"));
		doThrow(new IllegalStateException("s1")).when(ledger)
			.markPendingSettlement(eq("s1"), eq("v1"), eq(3L), any(), anyString());
		assertThatThrownBy(() -> AiSettlementService.settleOrDefer(writer, ledger, bill, reply, 2)).hasMessage("v1");
		verify(ledger, times(2)).markPendingSettlement(eq("s1"), eq("v1"), eq(3L), any(), anyString());
		verify(ledger, never()).release(any(), any());
		assertThat(reply.getTotalTokens()).isEqualTo(3);
		assertThat(reply.getAmount()).isEqualByComparingTo("0.03");
	}

	@ParameterizedTest
	@ValueSource(strings = {"null", "{", "{}", "{\"messageDelta\":0,\"bill\":null}",
		"{\"messageDelta\":0,\"bill\":{\"tenantId\":\"s1\",\"requestId\":\"v1\",\"amount\":0.03}}",
		"{\"messageDelta\":0,\"bill\":{\"tenantId\":\"s1\",\"requestId\":\"v1\",\"totalTokens\":3}}"})
	void incompletePayloadDoesNotClaimOrRefundReservation(String payload) {
		quota(1, "month", 100, "1", "reject");
		quotas.reserve("s1", "v1", 10, new BigDecimal("0.1"));
		quotas.markPendingSettlement("s1", "v1", 3, new BigDecimal("0.03"), payload);
		var row = reservations.selectOneByQuery(com.mybatisflex.core.query.QueryWrapper.create().eq("tenant_id", "s1"));
		assertThatThrownBy(() -> settlement.reconcilePending(row)).isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("pending settlement");
		quotas.release("s1", "v1");
		assertThat(count("select count(*) from ai_quota_reservation where reservation_status='PENDING_SETTLE'")).isOne();
		assertThat(count("select used_tokens from ai_quota")).isEqualTo(10);
		assertThat(count("select count(*) from ai_bill")).isZero();
	}

	@ParameterizedTest
	@ValueSource(strings = {"settle", "expire", "reconcile"})
	void manyLongQuotaIdsSurviveRoundTripAndCorruptionFailsClosed(String path) {
		for (int i = 0; i < 20; i++) {
			// 不同周期标识保留 tenant_id + period 唯一约束，覆盖超长窗口快照。
			quota(Long.MAX_VALUE - i, "p" + i, 100, "1", "reject");
		}
		quotas.reserve("s1", "v1", 10, new BigDecimal("0.1"));
		var saved = jdbc.queryForObject("select quota_ids from ai_quota_reservation", String.class);
		assertThat(saved.length()).isGreaterThan(512);
		jdbc.update("update ai_quota_reservation set quota_ids=?", saved + ",");
		assertThatThrownBy(() -> quotas.release("s1", "v1")).isInstanceOf(IllegalStateException.class);
		assertThat(count("select sum(used_tokens) from ai_quota")).isEqualTo(200);
		jdbc.update("update ai_quota_reservation set quota_ids=?", saved);
		var bill = bill("v1", 3, "0.03");
		switch (path) {
			case "expire" -> {
				jdbc.update("update ai_quota_reservation set expire_at=?", LocalDateTime.now().minusMinutes(1));
				new AiQuotaReservationSweeperJob(reservations, quotas, settlement).sweep();
				assertThat(count("select count(*) from ai_quota_reservation where reservation_status='EXPIRED'")).isOne();
				assertThat(count("select count(*) from ai_quota where used_tokens=0 and used_amount=0")).isEqualTo(20);
				assertThat(count("select count(*) from ai_bill")).isZero();
				return;
			}
			case "reconcile" -> {
				var failed = mock(AiSettlementService.class);
				when(failed.settle(bill, null, 0)).thenThrow(new IllegalStateException("v1"));
				assertThatThrownBy(() -> AiSettlementService.settleOrDefer(failed, quotas, bill, null, 0)).hasMessage("v1");
				AiQuotaReservation row = reservations.selectOneByQuery(com.mybatisflex.core.query.QueryWrapper.create()
					.eq("reservation_status", "PENDING_SETTLE"));
				assertThat(row.getQuotaIds()).isEqualTo(saved);
				assertThat(settlement.reconcilePending(row)).isTrue();
				assertThat(settlement.reconcilePending(row)).isFalse();
			}
			default -> assertThat(settlement.settle(bill, null, 0)).isTrue();
		}
		assertThat(count("select count(*) from ai_quota where used_tokens=3 and used_amount=0.03")).isEqualTo(20);
		assertThat(count("select count(*) from ai_bill")).isOne();
	}

	@Test
	void existingBillDoesNotReapplySessionTotalsOrInsertAnotherBill() {
		quota(1, "month", 100, "1", "reject");
		quotas.reserve("s1", "v1", 10, new BigDecimal("0.1"));
		var bill = bill("v1", 3, "0.03");
		bills.insert(bill);
		jdbc.update("update ai_session set total_tokens=3, message_count=2");
		assertThat(settlement.settle(bill, null, 2)).isFalse();
		assertThat(count("select count(*) from ai_bill")).isOne();
		assertThat(count("select used_tokens from ai_quota")).isEqualTo(3);
		assertThat(count("select total_tokens + message_count from ai_session")).isEqualTo(5);
	}

	private void checkReservation() {
		assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
		assertThat(count("select count(*) from ai_quota_reservation where reservation_status='RESERVED'")).isOne();
	}

	private void awaitState(String state) throws Exception {
		for (int i = 0; i < 250; i++) {
			if (jdbc.queryForObject("select count(*) from ai_quota_reservation where reservation_status=?",
				Integer.class, state) == 1) {
				return;
			}
			Thread.sleep(20);
		}
		fail("No reservation reached " + state);
	}

	@Test
	void generatorReservesBeforeStreamingAndUsesReportedUsage() throws Exception {
		quota(1, "day", 5000, "10", "reject");
		var llm = mock(AiLlmClient.class);
		when(llm.reservedStream(any(), any(), anyInt())).thenAnswer(inv -> {
			checkReservation();
			return Flux.just("v1", "s1");
		});
		when(llm.extractUsage("s1")).thenReturn(new int[]{0, 0, 0});
		when(llm.extractDeltaContent("v1")).thenReturn("v1");
		when(llm.extractUsage("v1")).thenReturn(new int[]{3, 4, 7});
		var gen = new AiGenController(mock(AiModuleService.class), models(), llm, new ObjectMapper(), quotas, settlement);
		try (var login = mockStatic(StpUtil.class)) {
			login.when(StpUtil::getLoginIdAsLong).thenReturn(1L);
			TenantContext.execute("s1", () -> gen.stream("article", Map.of("prompt", "v1")));
			awaitState("SETTLED");
			assertThat(count("select used_tokens from ai_quota")).isEqualTo(7);
			assertThat(money("select amount from ai_bill where biz_type='generator'")).isEqualByComparingTo("0.011000");
		}
	}

	@Test
	void generatorReleasesReservationOnStreamFailure() throws Exception {
		quota(1, "day", 5000, "10", "reject");
		var llm = mock(AiLlmClient.class);
		when(llm.reservedStream(any(), any(), anyInt())).thenReturn(Flux.error(new IllegalStateException("v1")));
		var gen = new AiGenController(mock(AiModuleService.class), models(), llm, new ObjectMapper(), quotas, settlement);
		try (var login = mockStatic(StpUtil.class)) {
			login.when(StpUtil::getLoginIdAsLong).thenReturn(1L);
			TenantContext.execute("s1", () -> gen.stream("article", Map.of("prompt", "v1")));
			awaitState("RELEASED");
			assertThat(count("select used_tokens from ai_quota")).isZero();
			assertThat(count("select count(*) from ai_bill")).isZero();
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void generatorCancellationReleasesUnusedEstimateAndSettlesAnyOutput(boolean partial) throws Exception {
		quota(1, "day", 5000, "10", "reject");
		var llm = mock(AiLlmClient.class);
		var ready = new CountDownLatch(1);
		var stopped = new CountDownLatch(1);
		var idle = Flux.<String>never().doOnSubscribe(sub -> ready.countDown()).doOnCancel(stopped::countDown);
		when(llm.reservedStream(any(), any(), anyInt())).thenReturn(partial ? Flux.just("v1").concatWith(idle) : idle);
		when(llm.extractDeltaContent("v1")).thenReturn("v1");
		when(llm.extractUsage("v1")).thenReturn(new int[]{2, 1, 3});
		var gen = new AiGenController(mock(AiModuleService.class), models(), llm, new ObjectMapper(), quotas, settlement);
		try (var login = mockStatic(StpUtil.class); var emitters = mockConstruction(SseEmitter.class)) {
			login.when(StpUtil::getLoginIdAsLong).thenReturn(1L);
			var emitter = TenantContext.execute("s1", () -> gen.stream("article", Map.of("prompt", "v1")));
			assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
			var callback = ArgumentCaptor.forClass(Runnable.class);
			verify(emitter).onTimeout(callback.capture());
			callback.getValue().run();
			assertThat(stopped.await(2, TimeUnit.SECONDS)).isTrue();
			awaitState(partial ? "SETTLED" : "RELEASED");
			assertThat(count("select used_tokens from ai_quota")).isEqualTo(partial ? 3 : 0);
			assertThat(money("select used_amount from ai_quota")).isEqualByComparingTo(partial ? "0.004" : "0");
			assertThat(count("select count(*) from ai_bill")).isEqualTo(partial ? 1 : 0);
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void openApiReleasesOnUpstreamErrorOrCancellation(boolean canceled) {
		quota(1, "day", 5000, "10", "reject");
		var llm = mock(AiLlmClient.class);
		when(llm.reservedChat(any(), any(), anyInt())).thenAnswer(inv -> {
			checkReservation();
			throw canceled ? new CancellationException("v1") : new IllegalStateException("v1");
		});
		var secrets = mock(AiSecretBizService.class);
		var secret = new AiSecret();
		secret.setTenantId("s1");
		when(secrets.authenticate(any())).thenReturn(secret);
		var api = new AiOpenApiController(secrets, models(), quotas, settlement, llm, new ObjectMapper(), mock(OpenApiGate.class));
		assertThatThrownBy(() -> api.chatCompletions(new MockHttpServletRequest(), """
			{"messages":[{"content":"v1"}]}
			""")).isInstanceOf(ServiceException.class);
		assertThat(count("select count(*) from ai_quota_reservation where reservation_status='RELEASED'")).isOne();
		assertThat(count("select used_tokens from ai_quota")).isZero();
		assertThat(money("select used_amount from ai_quota")).isZero();
		assertThat(count("select count(*) from ai_bill")).isZero();
	}

	@Test
	void canceledStreamWithOnlyEmptyUsageDoesNotChargeThePrompt() throws Exception {
		quota(1, "day", 5000, "10", "reject");
		var signal = new CountDownLatch(1);
		var llm = mock(AiLlmClient.class);
		// 部分兼容接口在每个数据帧中给出空 usage，直到最后一帧才返回消耗量。
		when(llm.extractUsage("v1")).thenReturn(new int[]{0, 0, 0});
		when(llm.reservedStream(any(), any(), anyInt())).thenReturn(Flux.just("v1")
			.concatWith(Flux.<String>never().doOnSubscribe(subscription -> signal.countDown())));
		var cancel = new AiStreamCancellation(ReplicaInvalidations.local(), Optional.empty(), true);
		try (var login = mockStatic(StpUtil.class)) {
			login.when(StpUtil::getLoginIdAsLong).thenReturn(1L);
			var service = chat(cancel, llm);
			TenantContext.execute("s1", () -> service.stream(1L, null, "v1", "tok-a-v1"));
			assertThat(signal.await(5, TimeUnit.SECONDS)).isTrue();
			TenantContext.execute("s1", () -> service.stop("tok-a-v1"));
			for (int i = 0; i < 250 && cancel.running("s1", "tok-a-v1"); i++) {
				Thread.sleep(20);
			}
			assertThat(cancel.running("s1", "tok-a-v1")).isFalse();
			assertThat(count("select count(*) from ai_message where status='canceled'")).isOne();
			assertThat(count("select count(*) from ai_quota_reservation where reservation_status='RELEASED'")).isOne();
			assertThat(count("select count(*) from ai_bill")).isZero();
			assertThat(count("select used_tokens from ai_quota")).isZero();
			assertThat(money("select used_amount from ai_quota")).isZero();
		}
	}

	@Test
	void openApiReservesAndUsesActualResponseUsage() throws Exception {
		quota(1, "month", 5000, "10", "reject");
		var json = new ObjectMapper();
		var llm = mock(AiLlmClient.class);
		when(llm.reservedChat(any(), any(), anyInt())).thenAnswer(inv -> {
			checkReservation();
			return json.readTree("""
				{"choices":[{"message":{"content":"v1"}}],"usage":{"prompt_tokens":2,"completion_tokens":5,"total_tokens":7}}
				""");
		});
		var secrets = mock(AiSecretBizService.class);
		var secret = new AiSecret();
		secret.setTenantId("s1");
		when(secrets.authenticate(any())).thenReturn(secret);
		var api = new AiOpenApiController(secrets, models(), quotas, settlement, llm, json, mock(OpenApiGate.class));
		api.chatCompletions(new MockHttpServletRequest(), """
			{"messages":[{"content":"v1"}]}
			""");
		assertThat(money("select amount from ai_bill where biz_type='openapi'")).isEqualByComparingTo("0.012000");
		assertThat(count("select used_tokens from ai_quota")).isEqualTo(7);
	}

	private AiChatBizService chat(AiStreamCancellation cancel, AiLlmClient llm) {
		return chat(cancel, llm, quotas);
	}

	private AiChatBizService chat(AiStreamCancellation cancel, AiLlmClient llm, AiQuotaBizService ledger) {
		return new AiChatBizService(mock(AiModuleService.class), sessions, messages, bills, models(),
			mock(AiKnowledgeBizService.class), llm, new ObjectMapper(), ledger, settlement, cancel,
			db.transactional(new AiGenerationService(messages)));
	}

	@Test
	@SuppressWarnings("unchecked")
	void redisStopCancelsSubscriptionAndSettlesPartialUsage() throws Exception {
		quota(1, "day", 5000, "10", "reject");
		var redis = mock(StringRedisTemplate.class);
		ValueOperations<String, String> values = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(values);
		var a = new ReplicaInvalidations(Optional.of(redis), false);
		var b = new ReplicaInvalidations(Optional.of(redis), false);
		var podA = new AiStreamCancellation(a, Optional.of(redis), false);
		var podB = new AiStreamCancellation(b, Optional.of(redis), false);
		doAnswer(inv -> {
			String payload = inv.getArgument(1);
			a.onMessage(new org.springframework.data.redis.connection.DefaultMessage(
				new byte[0], payload.getBytes(java.nio.charset.StandardCharsets.UTF_8)), null);
			return 1L;
		}).when(redis).convertAndSend(anyString(), any());
		var received = new CountDownLatch(1);
		var disposed = new CountDownLatch(1);
		var llm = mock(AiLlmClient.class);
		when(llm.reservedStream(any(), any(), anyInt())).thenAnswer(inv -> {
			checkReservation();
			return Flux.just("v1").concatWith(Flux.<String>never().doOnSubscribe(s -> received.countDown()))
				.doOnCancel(disposed::countDown);
		});
		when(llm.extractDeltaContent("v1")).thenReturn("v1");
		try (var login = mockStatic(StpUtil.class)) {
			login.when(StpUtil::getLoginIdAsLong).thenReturn(1L);
			String rid = "tok-a-v1";
			TenantContext.execute("s1", () -> chat(podA, llm).stream(1L, null, "v1", rid));
			assertThat(received.await(5, TimeUnit.SECONDS)).isTrue();
			TenantContext.execute("s1", () -> chat(podB, llm).stop(rid));
			assertThat(disposed.await(1, TimeUnit.SECONDS)).isTrue();
			verify(values).set(eq("mugsun:ai:cancel:{tok-a-v1}:s1"), eq("1"), any(java.time.Duration.class));
			awaitState("SETTLED");
			assertThat(count("select count(*) from ai_message where status='canceled' and content='v1'")).isOne();
			assertThat(count("select used_tokens from ai_quota")).isEqualTo(2);
			assertThat(money("select amount from ai_bill")).isEqualByComparingTo("0.003000");
			assertThat(count("select total_tokens from ai_session")).isEqualTo(2);
		}
	}

	public static class FailWrite implements org.h2.api.Trigger {
		@Override
		public void fire(java.sql.Connection connection, Object[] before, Object[] after) {
			throw new IllegalStateException("v1");
		}
	}
}
