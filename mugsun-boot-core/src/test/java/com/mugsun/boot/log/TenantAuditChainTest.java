package com.mugsun.boot.log;

import cn.hutool.crypto.SmUtil;
import com.mugsun.boot.common.crypto.Sm2Util;
import com.mugsun.boot.log.entity.SysOperLog;
import com.mugsun.boot.log.spi.OperLogEntry;
import com.mugsun.boot.tenant.TenantContext;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 按租户分链等保审计 TDD 测试（覆盖跨租户并发零互锁、缓存 last_hash 零扫表、篡改必检出、
 * 历史全局链平滑过渡、截断锚点、异常兜底与 demo 锁超时）。
 */
class TenantAuditChainTest {

	@BeforeAll
	static void initSm2() throws Exception {
		Method gen = Sm2Util.class.getDeclaredMethod("generateKeyPair");
		gen.setAccessible(true);
		String[] kp = (String[]) gen.invoke(null);
		Method init = Sm2Util.class.getDeclaredMethod("init", String.class, String.class);
		init.setAccessible(true);
		init.invoke(null, kp[0], kp[1]);
	}

	@Test
	@DisplayName("结构守卫：消灭全局 appendLock 并暴露按租户独立验链 verifyTenant 入口")
	void operationLogServiceUsesPerTenantLocksAndSupportsVerifyTenant() {
		boolean hasGlobalAppendLock = Arrays.stream(OperationLogService.class.getDeclaredFields())
			.map(Field::getName)
			.anyMatch("appendLock"::equals);
		assertThat(hasGlobalAppendLock).isFalse();

		boolean hasVerifyTenant = Arrays.stream(OperationLogService.class.getMethods())
			.map(Method::getName)
			.anyMatch("verifyTenant"::equals);
		assertThat(hasVerifyTenant).isTrue();
	}

	@Test
	@DisplayName("规范化租户键与防分叉令牌：跨租户创世零碰撞、同租户分叉同令牌、长度固定 64")
	void tenantNormalizationAndChainPrevTokenSemantics() {
		assertThat(OperationLogService.normalizeChainTenantId(null)).isEqualTo(OperationLogService.ANONYMOUS_TENANT_KEY);
		assertThat(OperationLogService.normalizeChainTenantId("   ")).isEqualTo(OperationLogService.ANONYMOUS_TENANT_KEY);
		assertThat(OperationLogService.normalizeChainTenantId(" 100001 ")).isEqualTo("100001");

		String tokA = OperationLogService.chainPrevToken("100001", OperationLogService.GENESIS);
		String tokB = OperationLogService.chainPrevToken("100002", OperationLogService.GENESIS);
		assertThat(tokA).hasSize(64).isNotEqualTo(tokB);
		assertThat(tokA).isEqualTo(OperationLogService.chainPrevToken("100001", OperationLogService.GENESIS));

		SysOperLog sample = new SysOperLog();
		assertThat(OperationLogService.isTenantChainedRecord(null, "100001")).isFalse();
		assertThat(OperationLogService.isTenantChainedRecord(sample, "100001")).isFalse();
		sample.setPrevHash(OperationLogService.GENESIS);
		assertThat(OperationLogService.isTenantChainedRecord(sample, "100001")).isFalse();
		sample.setChainPrev(tokA);
		assertThat(OperationLogService.isTenantChainedRecord(sample, "100001")).isTrue();
		assertThat(OperationLogService.isTenantChainedRecord(sample, "100002")).isFalse();
	}

	@Test
	@DisplayName("跨租户 100% 并发零互锁：租户 A 持锁卡住期间，租户 B 无阻塞完成多笔写入")
	void differentTenantsNeverBlockEachOther() throws Exception {
		CountDownLatch tenantAEnteredLock = new CountDownLatch(1);
		CountDownLatch releaseTenantA = new CountDownLatch(1);
		InMemoryChainStore store = new InMemoryChainStore() {
			@Override
			public OperationLogService.TenantChainHead lockOrCreateTenantHead(String tenantKey) {
				OperationLogService.TenantChainHead head = super.lockOrCreateTenantHead(tenantKey);
				if ("t-alpha".equals(tenantKey)) {
					tenantAEnteredLock.countDown();
					try {
						releaseTenantA.await(10, TimeUnit.SECONDS);
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
					}
				}
				return head;
			}
		};
		OperationLogService service = new OperationLogService(store, false, 16);

		Thread tenantAThread = Thread.ofVirtual().start(() ->
			service.append(makeLog("t-alpha", "1", "/api/a/1")));
		assertThat(tenantAEnteredLock.await(5, TimeUnit.SECONDS)).isTrue();

		// 租户 A 正持锁卡住，租户 B 仍能在毫秒内独立连写 5 条且零阻塞
		long startNs = System.nanoTime();
		for (int i = 0; i < 5; i++) {
			service.append(makeLog("t-beta", "2", "/api/b/" + i));
		}
		long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
		assertThat(elapsedMs).as("租户 B 不得受租户 A 链头锁阻塞").isLessThan(3_000L);
		assertThat(service.verifyTenant("t-beta", null))
			.containsEntry("valid", true)
			.containsEntry("verified", 5)
			.containsEntry("tenantId", "t-beta");

		releaseTenantA.countDown();
		tenantAThread.join(5_000);
		assertThat(service.verifyTenant("t-alpha", null))
			.containsEntry("valid", true)
			.containsEntry("verified", 1);
	}

	@Test
	@DisplayName("多线程跨 4 租户并发写入 100 条：每租户独立成链、缓存 last_hash 零扫表、单租户与全量验链均 100% 通过")
	void multiTenantConcurrentAppendsKeepIndependentValidChains() throws Exception {
		InMemoryChainStore store = new InMemoryChainStore();
		OperationLogService service = new OperationLogService(store, false, 64);

		List<String> tenants = List.of("000000", "100001", "100002", "");
		int perTenant = 25;
		CountDownLatch ready = new CountDownLatch(tenants.size() * perTenant);
		CountDownLatch go = new CountDownLatch(1);
		try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
			for (String tenant : tenants) {
				for (int i = 0; i < perTenant; i++) {
					final int seq = i;
					pool.submit(() -> {
						ready.countDown();
						try {
							go.await();
						} catch (InterruptedException e) {
							Thread.currentThread().interrupt();
						}
						String uri = "/api/" + (tenant.isEmpty() ? "anon" : tenant) + "/" + seq;
						if (tenant.isEmpty()) {
							TenantContext.ignore(() -> {
								service.append(makeLog(null, "u" + seq, uri));
								return null;
							});
						} else {
							TenantContext.execute(tenant, () -> service.append(makeLog(null, "u" + seq, uri)));
						}
					});
				}
			}
			assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
			go.countDown();
		}

		// 写入阶段从未触发大表查询（全部直取链头表 last_hash）
		assertThat(store.tableQueryCount.get()).isZero();
		assertThat(store.logs).hasSize(100);
		assertThat(store.heads.keySet()).containsExactlyInAnyOrder("000000", "100001", "100002", "__ANON__");
		for (OperationLogService.TenantChainHead h : store.heads.values()) {
			assertThat(h.chainCount()).isEqualTo(perTenant);
			assertThat(h.lastLogId()).isPositive();
			assertThat(h.lastHash()).hasSize(64);
		}

		// 每租户独立验链
		for (String tenant : List.of("000000", "100001", "100002", OperationLogService.ANONYMOUS_TENANT_KEY)) {
			Map<String, Object> r = service.verifyTenant(tenant, null);
			assertThat(r)
				.as("租户 " + tenant + " 独立验链: " + r)
				.containsEntry("valid", true)
				.containsEntry("verified", perTenant)
				.containsEntry("tenantId", tenant)
				.containsEntry("tenantCount", 1);
		}

		// 全量验链（4 租户共 100 条）与窗口验链（verifyChain 兼容入口）
		Map<String, Object> full = service.verify(null);
		assertThat(full)
			.containsEntry("valid", true)
			.containsEntry("verified", 100)
			.containsEntry("tenantCount", 4);
		Map<String, Object> win = service.verifyChain(20);
		assertThat(win)
			.containsEntry("valid", true)
			.containsEntry("verified", 20);
	}

	@Test
	@DisplayName("篡改检测：改内容、伪造签名、删中间行、删首行均被精确定位且不误伤其他健康租户")
	void tamperingAnyRowIsDetectedPreciselyWithoutAffectingHealthyTenants() {
		InMemoryChainStore store = new InMemoryChainStore();
		OperationLogService service = new OperationLogService(store, false, 16);

		for (int i = 0; i < 4; i++) {
			service.append(makeLog("t1", "op1", "/t1/" + i));
			service.append(makeLog("t2", "op2", "/t2/" + i));
		}

		// 1) 修改内容字段（IP 篡改）
		SysOperLog t1Row2 = store.logsForTenant("t1").get(1);
		String origIp = t1Row2.getIp();
		t1Row2.setIp("198.51.100.99");
		Map<String, Object> r1 = service.verifyTenant("t1", null);
		assertThat(r1).containsEntry("valid", false).containsEntry("tamperedId", t1Row2.getId())
			.containsEntry("tamperedTenantId", "t1").containsEntry("verifiedBefore", 1);
		// 租户 t2 完全健康不受影响
		assertThat(service.verifyTenant("t2", null)).containsEntry("valid", true).containsEntry("verified", 4);
		t1Row2.setIp(origIp);

		// 2) 伪造 SM2 签名
		String origSign = t1Row2.getSign();
		t1Row2.setSign("deadbeef");
		Map<String, Object> r2 = service.verify(null);
		assertThat(r2).containsEntry("valid", false).containsEntry("tamperedId", t1Row2.getId());
		t1Row2.setSign(origSign);

		// 3) 删除中间行 -> 后继记录链断裂
		SysOperLog deletedMid = store.logsForTenant("t1").get(1);
		SysOperLog nextAfterMid = store.logsForTenant("t1").get(2);
		store.logs.remove(deletedMid);
		Map<String, Object> r3 = service.verifyTenant("t1", null);
		assertThat(r3).containsEntry("valid", false).containsEntry("tamperedId", nextAfterMid.getId())
			.containsEntry("verifiedBefore", 1);
		store.logs.add(deletedMid);
		store.logs.sort(Comparator.comparingLong(SysOperLog::getId));

		// 4) 删除首行 -> 全量验链捕获（创世失配）
		SysOperLog deletedFirst = store.logsForTenant("t1").get(0);
		SysOperLog second = store.logsForTenant("t1").get(1);
		store.logs.remove(deletedFirst);
		Map<String, Object> r4 = service.verifyTenant("t1", null);
		assertThat(r4).containsEntry("valid", false).containsEntry("tamperedId", second.getId())
			.containsEntry("verifiedBefore", 0);
	}

	@Test
	@DisplayName("平滑兼容 V19 前存量全局链记录并无缝过渡到按租户分链，篡改旧记录照样检出")
	void seamlesslyVerifiesLegacyGlobalChainFollowedByTenantChains() {
		InMemoryChainStore store = new InMemoryChainStore();
		// 构造 3 条 V19 前存量全局链记录（chain_prev = prev_hash，跨租户串成单链）
		SysOperLog g1 = signLegacy(1L, "t1", "/legacy/1", OperationLogService.GENESIS);
		SysOperLog g2 = signLegacy(2L, "t2", "/legacy/2", g1.getRecordHash());
		SysOperLog g3 = signLegacy(3L, "t1", "/legacy/3", g2.getRecordHash());
		// 再加一条 V52 前无 record_hash 历史记录（应跳过）
		SysOperLog unhashed = makeLog("t1", "old", "/ancient");
		unhashed.setId(0L);
		store.logs.addAll(List.of(unhashed, g1, g2, g3));
		store.idGen.set(10L);
		// 模拟 V19 迁移回填各租户最新链头
		store.heads.put("t1", new OperationLogService.TenantChainHead("t1", 3L, g3.getRecordHash(), 2L, 0L, "0"));
		store.heads.put("t2", new OperationLogService.TenantChainHead("t2", 2L, g2.getRecordHash(), 1L, 0L, "0"));

		OperationLogService service = new OperationLogService(store, false, 16);
		// V19 升级后：t1 与 t2 各自独立追加新日志
		service.append(makeLog("t1", "op1", "/new/t1/1"));
		service.append(makeLog("t2", "op2", "/new/t2/1"));
		service.append(makeLog("t1", "op1", "/new/t1/2"));

		// 全量验链：3 条旧全局链 + 3 条新租户分链 = 6 条全过
		Map<String, Object> full = service.verify(null);
		assertThat(full).containsEntry("valid", true).containsEntry("verified", 6).containsEntry("tenantCount", 2);
		// 单租户独立验链也全过
		assertThat(service.verifyTenant("t1", null)).containsEntry("valid", true).containsEntry("verified", 4);
		assertThat(service.verifyTenant("t2", null)).containsEntry("valid", true).containsEntry("verified", 2);

		// 篡改存量旧链第 2 条记录 -> 全量验链必检出
		g2.setParams("{\"tampered\":true}");
		assertThat(service.verify(null)).containsEntry("valid", false).containsEntry("tamperedId", 2L);
	}

	@Test
	@DisplayName("保留期清理/删分区后按租户截断锚点续验不假断链，且忽略锚点边界内残留行")
	void respectsPerTenantTruncationAnchorsAfterRetentionPurge() {
		InMemoryChainStore store = new InMemoryChainStore();
		OperationLogService service = new OperationLogService(store, false, 16);

		for (int i = 0; i < 5; i++) {
			service.append(makeLog("t1", "op1", "/t1/" + i));
			service.append(makeLog("t2", "op2", "/t2/" + i));
		}
		List<SysOperLog> t1Logs = store.logsForTenant("t1");
		SysOperLog anchorRow = t1Logs.get(2); // 删掉前 3 条，留第 3 条为锚点（故意留第 2 条模拟时钟偏差残留）
		store.logs.remove(t1Logs.get(0));
		store.logs.remove(t1Logs.get(2));
		OperationLogService.TenantChainHead oldHead = store.heads.get("t1");
		store.heads.put("t1", new OperationLogService.TenantChainHead(
			"t1", oldHead.lastLogId(), oldHead.lastHash(), oldHead.chainCount(),
			anchorRow.getId(), anchorRow.getRecordHash()));

		// t1 从锚点后 2 条续验通过，t2 全量 5 条通过
		assertThat(service.verifyTenant("t1", null)).containsEntry("valid", true).containsEntry("verified", 2);
		assertThat(service.verify(null)).containsEntry("valid", true).containsEntry("verified", 7);
	}

	@Test
	@DisplayName("异常与兜底：DuplicateKey 重试一次成功、demo 55P03 超时计数丢弃、异步匿名满载同步兜底")
	void handlesDuplicateKeyRetryDemoLockTimeoutAndAnonymousFallback() throws Exception {
		AtomicBoolean failFirstInsert = new AtomicBoolean(true);
		InMemoryChainStore store = new InMemoryChainStore() {
			@Override
			public void insertLog(SysOperLog log, String rawTenant) {
				if (failFirstInsert.compareAndSet(true, false)) {
					throw new DuplicateKeyException("uk_oper_log_chain_prev");
				}
				super.insertLog(log, rawTenant);
			}
		};
		OperationLogService service = new OperationLogService(store, false, 1);
		service.saveAsync((OperLogEntry) null); // null 安全忽略
		service.append(makeLog("t1", "op", "/retry-once"));
		assertThat(store.logs).hasSize(1);
		assertThat(service.verifyTenant("t1", null)).containsEntry("valid", true).containsEntry("verified", 1);

		// demo 55P03 锁超时计数丢弃，非 55P03 异常上抛
		InMemoryChainStore demoStore = new InMemoryChainStore() {
			@Override
			public void executeInDemoLogTx(Runnable action) {
				throw new RuntimeException(new SQLException("lock timeout", "55P03"));
			}
		};
		OperationLogService demoSvc = new OperationLogService(demoStore, true, 4);
		demoSvc.append(makeLog("000000", "1", "/demo/timeout"));
		assertThat(demoSvc.demoLockTimeoutDroppedCount()).isEqualTo(1L);
		assertThat(OperationLogService.isLockTimeout(new RuntimeException(new SQLException("x", "55P03")))).isTrue();
		assertThat(OperationLogService.isLockTimeout(new RuntimeException(new SQLException("x", "42501")))).isFalse();

		// advanceTenantHead 更新行数 != 1 必须快速失败
		InMemoryChainStore brokenHeadStore = new InMemoryChainStore() {
			@Override
			public int advanceTenantHead(String tenantKey, long newLogId, String newHash) {
				return 0;
			}
		};
		OperationLogService brokenSvc = new OperationLogService(brokenHeadStore, false, 4);
		assertThatThrownBy(() -> brokenSvc.append(makeLog("t1", "1", "/bad-head")))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("sys_oper_log_tenant_chain");

		// saveAsync(OperLogEntry) 正常落库
		InMemoryChainStore asyncStore = new InMemoryChainStore();
		OperationLogService asyncSvc = new OperationLogService(asyncStore, false, 2);
		asyncSvc.saveAsync(new OperLogEntry("t", "m", "POST", "/async", "{}", "1", "127.0.0.1", 1, null, 5L));
		long deadline = System.currentTimeMillis() + 5_000;
		while (asyncStore.logs.isEmpty() && System.currentTimeMillis() < deadline) {
			Thread.sleep(20);
		}
		assertThat(asyncStore.logs).hasSize(1);

		// demo 正常写入路径（非超时）必须真实落库
		InMemoryChainStore demoOkStore = new InMemoryChainStore();
		OperationLogService demoOkSvc = new OperationLogService(demoOkStore, true, 4);
		demoOkSvc.append(makeLog("000000", "1", "/demo/ok"));
		assertThat(demoOkStore.logs).hasSize(1);
		assertThat(demoOkSvc.verifyTenant("000000", null)).containsEntry("valid", true).containsEntry("verified", 1);

		// 匿名排队满时转同步兜底，同步兜底失败才计入 anonymousDroppedCount
		CountDownLatch anonLocked = new CountDownLatch(1);
		CountDownLatch anonRelease = new CountDownLatch(1);
		AtomicBoolean failNextSync = new AtomicBoolean(false);
		InMemoryChainStore anonStore = new InMemoryChainStore() {
			@Override
			public OperationLogService.TenantChainHead lockOrCreateTenantHead(String tenantKey) {
				if (failNextSync.get()) {
					throw new RuntimeException("sync-fallback-db-down");
				}
				OperationLogService.TenantChainHead head = super.lockOrCreateTenantHead(tenantKey);
				if (anonLocked.getCount() > 0) {
					anonLocked.countDown();
					try {
						anonRelease.await(5, TimeUnit.SECONDS);
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
					}
				}
				return head;
			}
		};
		OperationLogService anonSvc = new OperationLogService(anonStore, false, 1);
		anonSvc.saveAsync(makeLog(null, null, "/anon/1"));
		assertThat(anonLocked.await(5, TimeUnit.SECONDS)).isTrue();
		// 第 2 条匿名在名额占满时改走同步兜底（用另一租户键避免等锁，并触发失败分支）
		failNextSync.set(true);
		anonSvc.saveAsync(makeLog("t-overflow", null, "/anon/overflow"));
		assertThat(anonSvc.anonymousSyncFallbackCount()).isEqualTo(1L);
		assertThat(anonSvc.anonymousDroppedCount()).isEqualTo(1L);
		failNextSync.set(false);
		anonRelease.countDown();

		// 存量全局链截断锚点（PARAM_CHAIN_ANCHOR）+ 窗口验签 + 禁止切换租户分链后降级回旧全局链
		InMemoryChainStore legacyAnchorStore = new InMemoryChainStore();
		SysOperLog old1 = signLegacy(10L, "t1", "/old/1", OperationLogService.GENESIS);
		SysOperLog old2 = signLegacy(20L, "t2", "/old/2", old1.getRecordHash());
		SysOperLog old3 = signLegacy(30L, "t1", "/old/3", old2.getRecordHash());
		legacyAnchorStore.logs.addAll(List.of(old1, old2, old3));
		legacyAnchorStore.legacyAnchor = "10:" + old1.getRecordHash();
		OperationLogService legacySvc = new OperationLogService(legacyAnchorStore, false, 4);
		assertThat(legacySvc.verify(null)).containsEntry("valid", true).containsEntry("verified", 2);
		assertThat(legacySvc.verify(2)).containsEntry("valid", true).containsEntry("verified", 2);

		// 禁止在已有租户分链记录之后再混入旧全局链记录（防降级篡改）
		InMemoryChainStore downgradeStore = new InMemoryChainStore();
		OperationLogService downgradeSvc = new OperationLogService(downgradeStore, false, 4);
		downgradeSvc.append(makeLog("t1", "1", "/post-v19"));
		SysOperLog forgedLegacy = signLegacy(9999L, "t1", "/forged-legacy", downgradeStore.logs.get(0).getRecordHash());
		downgradeStore.logs.add(forgedLegacy);
		assertThat(downgradeSvc.verify(null)).containsEntry("valid", false).containsEntry("tamperedId", 9999L);
	}

	private static SysOperLog makeLog(String tenantId, String operator, String uri) {
		SysOperLog l = new SysOperLog();
		l.setTenantId(tenantId);
		l.setTitle("audit-test");
		l.setMethod("Test#run");
		l.setRequestMethod("POST");
		l.setRequestUri(uri);
		l.setOperator(operator);
		l.setIp("127.0.0.1");
		l.setParams("{}");
		l.setStatus(1);
		l.setDuration(3L);
		return l;
	}

	private static SysOperLog signLegacy(long id, String tenantId, String uri, String prevHash) {
		SysOperLog l = makeLog(tenantId, "legacy", uri);
		l.setId(id);
		l.setPrevHash(prevHash);
		l.setChainPrev(prevHash);
		String hash = SmUtil.sm3(OperationLogService.canonical(l) + "|" + prevHash);
		l.setRecordHash(hash);
		l.setSign(Sm2Util.signHex(hash));
		return l;
	}

	/** 内存模拟按租户行锁链头表与唯一索引 uk_oper_log_chain_prev，用于高并发零外部依赖单测 */
	private static class InMemoryChainStore implements OperationLogService.ChainStore {
		final AtomicLong idGen = new AtomicLong(1000L);
		final AtomicInteger tableQueryCount = new AtomicInteger();
		final Map<String, ReentrantLock> rowLocks = new ConcurrentHashMap<>();
		final Map<String, OperationLogService.TenantChainHead> heads = new ConcurrentHashMap<>();
		final Set<String> uniqueChainPrev = ConcurrentHashMap.newKeySet();
		final List<SysOperLog> logs = new CopyOnWriteArrayList<>();
		final ThreadLocal<ReentrantLock> heldRowLock = new ThreadLocal<>();
		volatile String legacyAnchor;

		@Override
		public OperationLogService.TenantChainHead lockOrCreateTenantHead(String tenantKey) {
			ReentrantLock lock = rowLocks.computeIfAbsent(tenantKey, k -> new ReentrantLock());
			lock.lock();
			heldRowLock.set(lock);
			return heads.computeIfAbsent(tenantKey, k ->
				new OperationLogService.TenantChainHead(k, 0L, OperationLogService.GENESIS, 0L, 0L, OperationLogService.GENESIS));
		}

		@Override
		public int advanceTenantHead(String tenantKey, long newLogId, String newHash) {
			OperationLogService.TenantChainHead cur = heads.get(tenantKey);
			if (cur == null) {
				return 0;
			}
			heads.put(tenantKey, new OperationLogService.TenantChainHead(
				tenantKey, newLogId, newHash, cur.chainCount() + 1, cur.anchorLogId(), cur.anchorHash()));
			return 1;
		}

		@Override
		public OperationLogService.TenantChainHead findTenantHead(String tenantKey) {
			return heads.get(tenantKey);
		}

		@Override
		public Map<String, OperationLogService.TenantChainHead> findAllTenantHeads() {
			return new LinkedHashMap<>(heads);
		}

		@Override
		public void executeInTx(Runnable action) {
			try {
				action.run();
			} finally {
				ReentrantLock l = heldRowLock.get();
				if (l != null) {
					heldRowLock.remove();
					l.unlock();
				}
			}
		}

		@Override
		public void executeInDemoLogTx(Runnable action) {
			executeInTx(action);
		}

		@Override
		public void insertLog(SysOperLog log, String rawTenant) {
			if (log.getChainPrev() != null && !uniqueChainPrev.add(log.getChainPrev())) {
				throw new DuplicateKeyException("uk_oper_log_chain_prev");
			}
			log.setId(idGen.incrementAndGet());
			logs.add(log);
		}

		@Override
		public List<SysOperLog> findRecentLogs(String tenantKey, int limit) {
			tableQueryCount.incrementAndGet();
			List<SysOperLog> filtered = filterByTenant(tenantKey);
			int from = Math.max(0, filtered.size() - limit);
			return new ArrayList<>(filtered.subList(from, filtered.size()));
		}

		@Override
		public List<SysOperLog> findLogsAfterId(String tenantKey, Long cursorId, int limit) {
			tableQueryCount.incrementAndGet();
			return filterByTenant(tenantKey).stream()
				.filter(l -> cursorId == null || (l.getId() != null && l.getId() > cursorId))
				.limit(limit)
				.toList();
		}

		@Override
		public String getLegacyChainAnchor() {
			return legacyAnchor;
		}

		List<SysOperLog> logsForTenant(String tenantKey) {
			return filterByTenant(tenantKey);
		}

		private List<SysOperLog> filterByTenant(String tenantKey) {
			return logs.stream()
				.filter(l -> tenantKey == null || tenantKey.equals(OperationLogService.normalizeChainTenantId(l.getTenantId())))
				.sorted(Comparator.comparingLong(l -> l.getId() == null ? 0L : l.getId()))
				.toList();
		}
	}
}
