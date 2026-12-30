package com.mugsun.boot.log;

import com.mugsun.boot.AbstractIntegrationTest;
import com.mugsun.boot.demo.LogDataSourceRouter;
import com.mugsun.boot.log.entity.SysOperLog;
import com.mugsun.boot.log.mapper.SysOperLogMapper;
import com.mugsun.boot.system.spi.ParamLookupPort;
import com.mugsun.boot.tenant.TenantContext;
import com.mybatisflex.core.row.Db;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 操作日志哈希链守卫：跨实例串行 + chain_prev 唯一兜底；未登录审计排队上限 */
class OperLogChainGuardTest extends AbstractIntegrationTest {

	@Autowired
	OperationLogService service;
	@Autowired
	SysOperLogMapper mapper;
	@Autowired
	ParamLookupPort paramLookupPort;
	@Autowired
	PlatformTransactionManager txManager;
	@Autowired
	LogDataSourceRouter logRouter;

	private long count() {
		return TenantContext.ignore(() -> Db.selectCount("SELECT count(*) FROM sys_oper_log"));
	}

	private static SysOperLog entry(String operator, String uri) {
		SysOperLog l = new SysOperLog();
		l.setTitle("chain-guard");
		l.setRequestMethod("POST");
		l.setRequestUri(uri);
		l.setOperator(operator);
		l.setStatus(1);
		return l;
	}

	private void awaitCount(long expected) throws InterruptedException {
		long deadline = System.currentTimeMillis() + 30_000;
		while (count() < expected && System.currentTimeMillis() < deadline) {
			Thread.sleep(50);
		}
		assertThat(count()).isEqualTo(expected);
	}

	@Test
	@Timeout(value = 90, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	void twoInstancesConcurrentAppendsKeepSingleChain() throws Exception {
		// 两个独立实例（各自的本地锁）模拟两个节点并发写，只能靠数据库租户链头行锁串行
		OperationLogService other = new OperationLogService(mapper, paramLookupPort, txManager, logRouter, 64);
		long before = count();
		CountDownLatch go = new CountDownLatch(1);
		for (int i = 0; i < 20; i++) {
			OperationLogService target = i % 2 == 0 ? service : other;
			int n = i;
			Thread.ofVirtual().start(() -> {
				try {
					go.await();
				} catch (InterruptedException ignored) {
				}
				TenantContext.execute(PLATFORM_TENANT, () -> target.saveAsync(entry("1", "/it/chain/" + n)));
			});
		}
		go.countDown();
		awaitCount(before + 20);
		Map<String, Object> r = service.verify(25);
		assertThat(r.get("valid")).as(String.valueOf(r)).isEqualTo(true);
		long dupChainPrev = TenantContext.ignore(() -> Db.selectCount(
			"SELECT count(*) FROM (SELECT chain_prev FROM sys_oper_log WHERE chain_prev IS NOT NULL GROUP BY chain_prev HAVING count(*) > 1) t"));
		assertThat(dupChainPrev).isZero();
		long dupTenantPrevHash = TenantContext.ignore(() -> Db.selectCount(
			"SELECT count(*) FROM (SELECT tenant_id, prev_hash FROM sys_oper_log WHERE chain_prev IS NOT NULL GROUP BY tenant_id, prev_hash HAVING count(*) > 1) t"));
		assertThat(dupTenantPrevHash).isZero();
	}

	@Test
	void duplicateChainPrevIsRejectedByUniqueIndex() {
		String head = "dup-" + System.nanoTime();
		Db.updateBySql("INSERT INTO sys_oper_log (id, title, chain_prev, is_deleted) VALUES (?, 'dup', ?, 0)", System.nanoTime(), head);
		assertThatThrownBy(() -> Db.updateBySql(
			"INSERT INTO sys_oper_log (id, title, chain_prev, is_deleted) VALUES (?, 'dup', ?, 0)", System.nanoTime() + 1, head))
			.hasMessageContaining("uk_oper_log_chain_prev");
		Db.updateBySql("DELETE FROM sys_oper_log WHERE chain_prev = ?", head);
	}

	@Test
	@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	void anonymousOverflowFallsBackToSyncAppendWhileAuthenticatedIsUnbounded() throws Exception {
		OperationLogService bounded = new OperationLogService(mapper, paramLookupPort, txManager, logRouter, 1);
		long before = count();
		CountDownLatch locked = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		// 另一事务占住匿名租户链头行锁，让排队的匿名审计任务卡住（不影响其他命名租户）
		Thread holder = Thread.ofVirtual().start(() -> new TransactionTemplate(txManager).executeWithoutResult(s -> {
			TenantContext.ignore(() -> Db.selectObjectList(
				"SELECT tenant_id FROM sys_oper_log_tenant_chain WHERE tenant_id = '__ANON__' FOR UPDATE"));
			locked.countDown();
			try {
				release.await(30, TimeUnit.SECONDS);
			} catch (InterruptedException ignored) {
			}
		}));
		assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
		// 第 1 条占满排队名额（异步卡在链头锁上）
		bounded.saveAsync(entry(null, "/it/anon/0"));
		// 其余 4 条在锁释放前并发进入：排队名额仍被第 1 条占着，必然走同步兜底并卡在链头锁上，不丢弃。
		//（若串行调用，锁一放、名额一还，后面的可能改走异步，计数就不确定了——故并发进入、释放前断言）
		java.util.List<Thread> overflow = new java.util.ArrayList<>();
		for (int i = 1; i < 5; i++) {
			final int n = i;
			overflow.add(Thread.ofVirtual().start(() -> bounded.saveAsync(entry(null, "/it/anon/" + n))));
		}
		Thread.sleep(500);
		assertThat(bounded.anonymousSyncFallbackCount()).isEqualTo(4);
		for (int i = 0; i < 3; i++) {
			TenantContext.execute(PLATFORM_TENANT, () -> bounded.saveAsync(entry("1", "/it/auth")));
		}
		release.countDown();
		holder.join();
		for (Thread t : overflow) {
			t.join(30_000);
			assertThat(t.isAlive()).isFalse();
		}
		// 5 条匿名审计一条不少：1 条排队 + 4 条同步兜底；同步兜底全程没有丢弃
		assertThat(bounded.anonymousDroppedCount()).isEqualTo(0);
		awaitCount(before + 5 + 3);
	}
}
