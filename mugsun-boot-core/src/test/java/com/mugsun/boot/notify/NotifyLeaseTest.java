package com.mugsun.boot.notify;

import com.mugsun.boot.notify.entity.SysNotifyTemplate;
import com.mugsun.boot.notify.mapper.SysNotifyTemplateMapper;
import com.mugsun.boot.notify.api.NotifyReceiver;
import com.mugsun.boot.tenant.TenantContext;
import java.util.Map;

import com.mugsun.boot.common.constant.NotifyConstants;
import com.mugsun.boot.common.tx.AfterCommit;
import com.mugsun.boot.common.tx.JdbcTransactionFixture;
import com.mugsun.boot.notify.channel.MessageChannel;
import com.mugsun.boot.notify.channel.NotifyMessage;
import com.mugsun.boot.notify.controller.NotifyRecordVO;
import com.mugsun.boot.notify.controller.SysNotifyRecordController;
import com.mugsun.boot.notify.entity.SysNotifyRecord;
import com.mugsun.boot.notify.mapper.SysNotifyRecordMapper;
import com.mugsun.boot.support.TestJson;
import com.mugsun.boot.system.spi.ParamLookupPort;
import com.mugsun.core.lock.template.LockHandle;
import com.mugsun.core.lock.template.LockTemplate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class NotifyLeaseTest {
	private JdbcTransactionFixture db;
	private SysNotifyRecordMapper mapper;
	private final MessageChannel channel = mock(MessageChannel.class);
	private final ParamLookupPort params = mock(ParamLookupPort.class);
	private NotifyDispatcher dispatcher;

	@BeforeEach
	void setup() throws Exception {
		db = new JdbcTransactionFixture();
		db.jdbc.execute("""
			create table sys_notify_record (
				id bigint primary key, batch_id bigint, tenant_id varchar, template_code varchar, channel varchar,
				receiver_id bigint, receiver_contact varchar, subject varchar, content varchar, content_summary varchar,
				status varchar, error_msg varchar, cost_ms bigint, retry_count int default 0,
				next_retry_time timestamp, lease_owner varchar, lease_until timestamp,
				create_time timestamp, update_time timestamp)
			""");
		mapper = db.mapper(SysNotifyRecordMapper.class);
		when(channel.code()).thenReturn(NotifyConstants.CHANNEL_SMS);
		when(channel.enabled()).thenReturn(true);
		dispatcher = new NotifyDispatcher(mapper, params, List.of(channel));
	}

	@AfterEach
	void stop() {
		db.close();
	}

	private void insert(long id, String status, LocalDateTime at) {
		db.jdbc.update("""
			insert into sys_notify_record (id, batch_id, tenant_id, channel, receiver_contact, status,
				create_time, next_retry_time, lease_until) values (?, 7, 's1', 'sms', ?, ?, ?, ?, ?)
			""", id, "13812345678", status, at, at, at);
	}

	@Test
	void scanRecoversAgedInitialDueFailureAndExpiredLeaseOnly() {
		var past = LocalDateTime.now().minusHours(1);
		var future = LocalDateTime.now().plusHours(1);
		insert(1, "INIT", past);
		insert(2, "FAILURE", past);
		insert(3, "PROCESSING", past);
		insert(4, "INIT", LocalDateTime.now());
		insert(5, "FAILURE", future);
		insert(6, "PROCESSING", future);
		var locks = mock(LockTemplate.class);
		when(locks.tryLock(NotifyConstants.RETRY_LOCK_NAME)).thenReturn(Optional.of(mock(LockHandle.class)));
		var job = new NotifyRetryJob(mapper, dispatcher, params, locks);
		job.scanAndRetry();
		job.scanAndRetry();
		assertThat(db.jdbc.queryForList("select status from sys_notify_record order by id", String.class))
			.containsExactly("SUCCESS", "SUCCESS", "SUCCESS", "INIT", "FAILURE", "PROCESSING");
		assertThat(mapper.selectOneById(2L).getRetryCount()).isOne();
		assertThat(mapper.selectOneById(3L).getLeaseUntil()).isNull();
		assertThat(mapper.selectOneById(1L).getLeaseOwner()).isNull();
		var message = ArgumentCaptor.forClass(NotifyMessage.class);
		verify(channel, times(3)).send(message.capture());
		assertThat(message.getValue().getReceiver().getPhone()).isEqualTo("13812345678");
	}

	@Test
	void concurrentDispatchAndStaleCompletionCannotDoublePublishOrOverwrite() throws Exception {
		insert(1, "INIT", LocalDateTime.now());
		var first = mapper.selectOneById(1L);
		var other = mapper.selectOneById(1L);
		try (var pool = Executors.newFixedThreadPool(2)) {
			var a = pool.submit(() -> dispatcher.retryOne(first, 3, 1));
			var b = pool.submit(() -> dispatcher.retryOne(other, 3, 1));
			a.get(5, TimeUnit.SECONDS);
			b.get(5, TimeUnit.SECONDS);
		}
		verify(channel).send(any());
		assertThat(mapper.selectOneById(1L).getStatus()).isEqualTo("SUCCESS");
		insert(2, "PROCESSING", LocalDateTime.now().minusHours(1));
		var expired = mapper.selectOneById(2L);
		var now = LocalDateTime.now();
		assertThat(mapper.claim(expired, "s1", now, now.plusMinutes(1))).isOne();
		assertThat(mapper.claim(expired, "v1", now, now.plusMinutes(1))).isZero();
		expired.setStatus("FAILURE");
		assertThat(mapper.complete(expired, "v1", now)).isZero();
		assertThat(mapper.selectOneById(2L).getLeaseOwner()).isEqualTo("s1");
	}

	@Test
	void transactionRollbackAndCommitControlDelivery() {
		var templates = mock(SysNotifyTemplateMapper.class);
		var template = new SysNotifyTemplate();
		template.setSubject("v1");
		template.setContent("v1");
		when(templates.selectOneByQuery(any())).thenReturn(template);
		var service = new NotifyService(templates, mapper, new NotifyTemplateRenderer(), dispatcher, db.manager);
		var receivers = List.of(NotifyReceiver.of(7L, "v1", null, "13812345678"));
		TenantContext.execute("s1", () -> {
			db.tx.executeWithoutResult(tx -> {
				service.send("v1", receivers, Map.of(), "sms");
				tx.setRollbackOnly();
			});
			verify(channel, never()).send(any());
			assertThat(db.jdbc.queryForObject("select count(*) from sys_notify_record", Integer.class)).isZero();
			db.tx.executeWithoutResult(tx -> {
				service.send("v1", receivers, Map.of(), "sms");
				verify(channel, never()).send(any());
			});
			verify(channel).send(any());
		});
	}

	@Test
	void sendInsideOuterAfterCommitCommitsInNewTransactionBeforeDispatch() throws Exception {
		var templates = mock(SysNotifyTemplateMapper.class);
		var template = new SysNotifyTemplate();
		template.setSubject("welcome");
		template.setContent("hello");
		when(templates.selectOneByQuery(any())).thenReturn(template);
		var observedVisible = new java.util.concurrent.atomic.AtomicInteger(-1);
		var asyncCheckingDispatcher = new NotifyDispatcher(mapper, params, List.of(channel)) {
			@Override
			public void dispatchAsync(Long batchId, String tenantId) {
				// 独立线程/独立连接读取，模拟 @Async 虚拟线程在另一数据库连接查询 INIT 流水
				try (var pool = Executors.newSingleThreadExecutor()) {
					int visible = pool.submit(() -> db.jdbc.queryForObject(
						"select count(*) from sys_notify_record where batch_id = ? and status = 'INIT'",
						Integer.class, batchId)).get(5, TimeUnit.SECONDS);
					observedVisible.set(visible);
				} catch (Exception e) {
					throw new RuntimeException(e);
				}
				super.dispatchAsync(batchId, tenantId);
			}
		};
		var service = new NotifyService(templates, mapper, new NotifyTemplateRenderer(),
			asyncCheckingDispatcher, db.manager);
		var receivers = List.of(NotifyReceiver.of(9L, "u9", null, "13812345678"));
		TenantContext.execute("s1", () -> db.tx.executeWithoutResult(tx ->
			AfterCommit.execute(() -> service.send("welcome", receivers, Map.of(), "sms"))));
		assertThat(observedVisible.get()).isEqualTo(1);
		verify(channel).send(any());
	}

	@Test
	void contactIsMaskedInViewAndKeptInternally() {
		insert(1, "INIT", LocalDateTime.now());
		var controller = new SysNotifyRecordController(mapper);
		assertThat(controller.detail(1L).getData().receiverContact()).isEqualTo("138****5678");
		var page = TenantContext.execute("s1", () -> controller.page(1, 10, 7L, null, null, null).getData());
		assertThat(page.getRecords().getFirst().receiverContact()).isEqualTo("138****5678");
		var row = mapper.selectOneById(1L);
		assertThat(row.getReceiverContact()).isEqualTo("13812345678");
		row.setChannel("mail");
		row.setReceiverContact("user@example.test");
		row.setErrorMsg(row.getReceiverContact());
		row.setContent(row.getReceiverContact());
		var view = NotifyRecordVO.from(row);
		assertThat(view.receiverContact()).isEqualTo("u***@example.test");
		assertThat(TestJson.prodJsonMapper().writeValueAsString(view)).doesNotContain("user@example.test", "leaseOwner");
		row.setChannel("v1");
		assertThat(NotifyRecordVO.from(row).receiverContact()).isEqualTo("***");
	}
}
