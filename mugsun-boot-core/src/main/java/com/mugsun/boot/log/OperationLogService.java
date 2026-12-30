package com.mugsun.boot.log;

import cn.hutool.crypto.SmUtil;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.mugsun.boot.common.constant.MonitorConstants;
import com.mugsun.boot.common.crypto.Sm2Util;
import com.mugsun.boot.config.BizTables;
import com.mugsun.boot.demo.LogDataSourceRouter;
import com.mugsun.boot.gen.DbDialects;
import com.mugsun.boot.gen.SqlDialect;
import com.mugsun.boot.log.entity.SysOperLog;
import com.mugsun.boot.log.mapper.SysOperLogMapper;
import com.mugsun.boot.log.spi.OperLogEntry;
import com.mugsun.boot.log.spi.OperLogSink;
import com.mugsun.boot.security.spi.OperLogChainVerifyPort;
import com.mugsun.boot.system.spi.ParamLookupPort;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.boot.tenant.TenantException;
import com.mugsun.boot.tenant.TenantTaskDecorator;
import com.mugsun.core.i18n.message.I18n;
import com.mybatisflex.core.datasource.DataSourceKey;
import com.mybatisflex.core.query.QueryWrapper;
import com.mybatisflex.core.row.Db;
import com.mybatisflex.core.row.Row;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 操作日志异步落库 + 按租户分链防篡改（SM3 哈希链 + SM2 签名，等保三级审计完整性）。
 * <p>每条记录 {@code record_hash = SM3(规范字段 ‖ prev_hash)}、{@code prev_hash} 指向同租户上一条 record_hash，
 * 并对 record_hash 做 SM2 签名。任一历史记录被改/删/插，其后同租户链哈希与签名即失配，验签可精确定位首个被篡改点。
 * <p>按租户分链（V19）：不同租户分别持独立内存锁（weak-values Caffeine）与数据库行锁
 * {@code sys_oper_log_tenant_chain(tenant_id)}，跨租户并发写 100% 零互锁；{@code last_hash} 直接缓存在链头表，
 * 彻底消除每次写入前对千万级 {@code sys_oper_log} 的 {@code ORDER BY id DESC LIMIT 1} 扫描。
 * <p>{@code chain_prev = SM3(tenantKey ‖ prev_hash)} 经唯一索引 {@code uk_oper_log_chain_prev} 做同租户防分叉兜底，
 * 同时不同租户创世/同内容零碰撞；兼容 V19 前存量全局链记录与历史全量验签接口。
 */
@Service
public class OperationLogService implements OperLogSink, OperLogChainVerifyPort {

	public static final String GENESIS = "0";
	public static final String ANONYMOUS_TENANT_KEY = "__ANON__";

	private static final Logger LOG = LoggerFactory.getLogger(OperationLogService.class);
	private static final int VERIFY_BATCH_SIZE = 1000;
	private static final int MAX_WINDOW_LIMIT = 50_000;

	/** demo：链头锁等待上限（只在本事务内生效），超时即放弃本条，不让日志线程无限排队 */
	static final String DEMO_LOCK_TIMEOUT = "SET LOCAL lock_timeout = '3s'";

	record TenantChainHead(String tenantId, long lastLogId, String lastHash, long chainCount,
						   long anchorLogId, String anchorHash) {
	}

	interface ChainStore {
		TenantChainHead lockOrCreateTenantHead(String tenantKey);

		int advanceTenantHead(String tenantKey, long newLogId, String newHash);

		TenantChainHead findTenantHead(String tenantKey);

		Map<String, TenantChainHead> findAllTenantHeads();

		void executeInTx(Runnable action);

		void executeInDemoLogTx(Runnable action);

		void insertLog(SysOperLog log, String rawTenant);

		List<SysOperLog> findRecentLogs(String tenantKey, int limit);

		List<SysOperLog> findLogsAfterId(String tenantKey, Long cursorId, int limit);

		String getLegacyChainAnchor();
	}

	/** 按租户粒度的内存锁（弱引用值：空闲租户可被 GC 回收，持有中强引用常驻栈帧防重复建锁） */
	private final Cache<String, ReentrantLock> tenantLocks = Caffeine.newBuilder().weakValues().build();

	private final ChainStore store;
	private final boolean routedDemo;
	private final AtomicLong demoLockTimeoutDropped = new AtomicLong();
	private final Semaphore anonymousPermits;
	private final AtomicLong anonymousDropped = new AtomicLong();
	private final AtomicLong anonymousSyncFallback = new AtomicLong();
	private final SimpleAsyncTaskExecutor executor;

	@Autowired
	public OperationLogService(SysOperLogMapper operLogMapper,
							   ParamLookupPort paramLookupPort,
							   PlatformTransactionManager txManager,
							   LogDataSourceRouter logRouter,
							   @Value("${mugsun.audit.anonymous-max-pending:64}") int anonymousMaxPending) {
		this(new MyBatisFlexChainStore(operLogMapper, paramLookupPort, txManager, logRouter),
			logRouter != null && logRouter.routed(),
			anonymousMaxPending);
	}

	OperationLogService(ChainStore store, boolean routedDemo, int anonymousMaxPending) {
		this.store = store;
		this.routedDemo = routedDemo;
		this.anonymousPermits = new Semaphore(Math.max(1, anonymousMaxPending));
		this.executor = new SimpleAsyncTaskExecutor("mugsun-oper-log-");
		this.executor.setVirtualThreads(true);
		this.executor.setTaskDecorator(new TenantTaskDecorator());
	}

	@Override
	public Map<String, Object> verifyChain(int limit) {
		return verify(limit);
	}

	/** 规范化租户链键：空或空白归入 {@value #ANONYMOUS_TENANT_KEY} */
	public static String normalizeChainTenantId(String tenantId) {
		if (tenantId == null || tenantId.isBlank()) {
			return ANONYMOUS_TENANT_KEY;
		}
		return tenantId.trim();
	}

	/** 同租户唯一防分叉令牌：固定 64 位 hex，跨租户创世零碰撞、同租户分叉必撞唯一索引 */
	static String chainPrevToken(String tenantKey, String prevHash) {
		return SmUtil.sm3(tenantKey + "|" + (prevHash == null ? "" : prevHash));
	}

	/** 判断记录是否按 V19 租户分链写入（历史全局链记录 chain_prev 为空或等于原 prev_hash） */
	static boolean isTenantChainedRecord(SysOperLog log, String tenantKey) {
		if (log == null || log.getChainPrev() == null || log.getPrevHash() == null) {
			return false;
		}
		return hashEquals(chainPrevToken(tenantKey, log.getPrevHash()), log.getChainPrev());
	}

	/** 常量时间哈希摘要比对（消除时序侧信道并满足 FindSecBugs UNSAFE_HASH_EQUALS 安全基线） */
	private static boolean hashEquals(String a, String b) {
		if (a == null || b == null) {
			return false;
		}
		return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
	}

	@Override
	public void saveAsync(OperLogEntry entry) {
		if (entry == null) {
			return;
		}
		SysOperLog log = new SysOperLog();
		log.setTitle(entry.title());
		log.setMethod(entry.method());
		log.setRequestMethod(entry.requestMethod());
		log.setRequestUri(entry.requestUri());
		log.setParams(entry.params());
		log.setOperator(entry.operator());
		log.setIp(entry.ip());
		log.setStatus(entry.status());
		log.setErrorMsg(entry.errorMsg());
		log.setDuration(entry.duration());
		saveAsync(log);
	}

	/**
	 * 异步落库（虚拟线程 + 租户/MDC 透传）；未登录请求受排队上限保护，
	 * 排队满时由调用线程同步落库兜底（不丢弃、业务不失败），同步落库失败才计数告警丢弃。
	 */
	public void saveAsync(SysOperLog log) {
		boolean anonymous = log.getOperator() == null || log.getOperator().isBlank();
		if (anonymous && !anonymousPermits.tryAcquire()) {
			long n = anonymousSyncFallback.incrementAndGet();
			if (n == 1 || n % 100 == 0) {
				LOG.warn("未登录请求审计排队已满，改由调用线程同步落库（累计 {} 条，uri={}）", n, log.getRequestUri());
			}
			try {
				append(log);
			} catch (RuntimeException e) {
				long d = anonymousDropped.incrementAndGet();
				LOG.warn("未登录请求审计同步落库也失败，已丢弃 {} 条（uri={}）：{}", d, log.getRequestUri(), e.getMessage());
			}
			return;
		}
		executor.execute(() -> {
			try {
				append(log);
			} catch (RuntimeException e) {
				LOG.warn("操作日志落库失败 uri={}: {}", log.getRequestUri(), e.getMessage());
			} finally {
				if (anonymous) {
					anonymousPermits.release();
				}
			}
		});
	}

	/** 运维/测试：demo 下等链头锁超时（lock_timeout）丢弃的操作日志条数 */
	public long demoLockTimeoutDroppedCount() {
		return demoLockTimeoutDropped.get();
	}

	/** 运维/测试：排队满后同步落库也失败而丢弃的未登录审计条数 */
	public long anonymousDroppedCount() {
		return anonymousDropped.get();
	}

	/** 运维/测试：排队满后由调用线程同步落库兜底的条数 */
	public long anonymousSyncFallbackCount() {
		return anonymousSyncFallback.get();
	}

	/** 按租户粒度串行化：仅锁定当前租户内存锁 + 行锁，不同租户 100% 并发零互锁 */
	void append(SysOperLog log) {
		String rawTenant = resolveRawTenant(log);
		String chainKey = normalizeChainTenantId(rawTenant);
		ReentrantLock lock = tenantLocks.get(chainKey, k -> new ReentrantLock());
		lock.lock();
		try {
			try {
				appendInTx(log, rawTenant, chainKey);
			} catch (DuplicateKeyException e) {
				// 另一节点抢先接上同一租户链头（理论被行锁挡住，此为兜底）：重读链头重试一次
				appendInTx(log, rawTenant, chainKey);
			}
		} finally {
			lock.unlock();
		}
	}

	private static String resolveRawTenant(SysOperLog log) {
		if (log.getTenantId() != null && !log.getTenantId().isBlank()) {
			return log.getTenantId().trim();
		}
		String ctx = TenantContext.current();
		return (ctx == null || ctx.isBlank()) ? null : ctx.trim();
	}

	private void appendInTx(SysOperLog log, String rawTenant, String chainKey) {
		if (routedDemo) {
			appendInDemoLogTx(log, rawTenant, chainKey);
			return;
		}
		store.executeInTx(() -> appendCore(log, rawTenant, chainKey));
	}

	private void appendInDemoLogTx(SysOperLog log, String rawTenant, String chainKey) {
		try {
			store.executeInDemoLogTx(() -> appendCore(log, rawTenant, chainKey));
		} catch (RuntimeException e) {
			if (!isLockTimeout(e)) {
				throw e;
			}
			long n = demoLockTimeoutDropped.incrementAndGet();
			LOG.warn("[demo] 操作日志等链头锁超时已丢弃（累计 {} 条）tenant={} uri={}", n, chainKey, log.getRequestUri());
		}
	}

	/** 事务核心：按租户锁链头行 → 直取缓存 last_hash → 算 SM3/SM2 → INSERT → 原子推进租户链头 */
	private void appendCore(SysOperLog log, String rawTenant, String chainKey) {
		TenantChainHead head = store.lockOrCreateTenantHead(chainKey);
		String prevHash = (head != null && head.lastHash() != null && !head.lastHash().isBlank())
			? head.lastHash() : GENESIS;
		log.setPrevHash(prevHash);
		log.setChainPrev(chainPrevToken(chainKey, prevHash));
		String recordHash = SmUtil.sm3(canonical(log) + "|" + prevHash);
		log.setRecordHash(recordHash);
		log.setSign(Sm2Util.signHex(recordHash));
		log.setId(null);
		if (rawTenant != null) {
			log.setTenantId(rawTenant);
		}
		store.insertLog(log, rawTenant);
		long newLogId = log.getId() != null ? log.getId() : (head == null ? 0L : head.lastLogId());
		int updated = store.advanceTenantHead(chainKey, newLogId, recordHash);
		if (updated != 1) {
			throw new IllegalStateException("租户链头 sys_oper_log_tenant_chain(" + chainKey + ") 更新行数为 " + updated + "，应为 1");
		}
	}

	/** PostgreSQL lock_timeout 触发：SQLSTATE 55P03 lock_not_available */
	static boolean isLockTimeout(Throwable e) {
		for (Throwable t = e; t != null; t = t.getCause()) {
			if (t instanceof SQLException se && "55P03".equals(se.getSQLState())) {
				return true;
			}
		}
		return false;
	}

	/**
	 * 按租户独立验链：利用 {@code idx_oper_log_tenant_chain_id (tenant_id, id)} 顺序扫该租户链条，
	 * 互不干扰其他租户，支持千万级多租户高频定点审计核查。
	 */
	public Map<String, Object> verifyTenant(String tenantId, Integer limit) {
		String chainKey = normalizeChainTenantId(tenantId);
		return verifyInternal(chainKey, limit);
	}

	/**
	 * 验签闭环（全租户兼容入口）：按 id 升序重算各租户哈希链 + 验证 SM2 签名，兼容 V19 前存量全局链记录平滑过渡。
	 *
	 * @param limit &gt;0 时只校最近 limit 条（有界内存，每租户窗口首条接受其边界 prev_hash）；否则全量从创世/截断锚点校起。
	 */
	public Map<String, Object> verify(Integer limit) {
		return verifyInternal(null, limit);
	}

	private Map<String, Object> verifyInternal(String singleTenantKey, Integer limit) {
		boolean windowed = limit != null && limit > 0;
		List<SysOperLog> windowLogs = null;
		if (windowed) {
			int capped = Math.min(limit, MAX_WINDOW_LIMIT);
			windowLogs = store.findRecentLogs(singleTenantKey, capped);
		}

		long legacyAnchorId = Long.MIN_VALUE;
		String legacyAnchorHash = GENESIS;
		Map<String, TenantChainHead> tenantHeads = Map.of();
		if (!windowed) {
			String anchor = store.getLegacyChainAnchor();
			if (anchor != null && anchor.contains(":")) {
				int idx = anchor.indexOf(':');
				String hash = anchor.substring(idx + 1);
				if (!hash.isBlank()) {
					legacyAnchorHash = hash;
				}
				try {
					legacyAnchorId = Long.parseLong(anchor.substring(0, idx).trim());
				} catch (NumberFormatException ignored) {
					legacyAnchorId = Long.MIN_VALUE;
				}
			}
			if (singleTenantKey != null) {
				TenantChainHead head = store.findTenantHead(singleTenantKey);
				if (head != null) {
					tenantHeads = Map.of(singleTenantKey, head);
				}
			} else {
				Map<String, TenantChainHead> loaded = store.findAllTenantHeads();
				tenantHeads = loaded == null ? Map.of() : loaded;
			}
		}

		String globalExpectedPrev = legacyAnchorHash;
		boolean seenLegacy = false;
		boolean seenAnyTenantChained = false;
		Map<String, String> tenantExpectedPrev = new HashMap<>();
		Set<String> tenantStarted = new HashSet<>();
		Set<String> verifiedTenants = new LinkedHashSet<>();
		int verified = 0;
		Long cursor = null;

		while (true) {
			List<SysOperLog> batch = windowed
				? windowLogs
				: store.findLogsAfterId(singleTenantKey, cursor, VERIFY_BATCH_SIZE);
			if (batch == null || batch.isEmpty()) {
				break;
			}
			for (SysOperLog row : batch) {
				if (row.getRecordHash() == null) {
					continue;
				}
				String tenantKey = normalizeChainTenantId(row.getTenantId());
				TenantChainHead head = tenantHeads.get(tenantKey);
				if (!windowed && row.getId() != null) {
					if (head != null && head.anchorLogId() > 0 && row.getId() <= head.anchorLogId()) {
						continue;
					}
					if ((head == null || head.anchorLogId() <= 0) && row.getId() <= legacyAnchorId) {
						continue;
					}
				}

				boolean tenantChained = isTenantChainedRecord(row, tenantKey);
				if (tenantChained) {
					seenAnyTenantChained = true;
					String expectedPrev;
					if (!tenantStarted.contains(tenantKey)) {
						tenantStarted.add(tenantKey);
						if (windowed) {
							expectedPrev = row.getPrevHash();
						} else if (tenantExpectedPrev.containsKey(tenantKey)) {
							expectedPrev = tenantExpectedPrev.get(tenantKey);
						} else if (head != null && head.anchorLogId() > 0
							&& head.anchorHash() != null && !head.anchorHash().isBlank()) {
							expectedPrev = head.anchorHash();
						} else if (legacyAnchorId > Long.MIN_VALUE && !hashEquals(GENESIS, legacyAnchorHash)) {
							expectedPrev = legacyAnchorHash;
						} else {
							expectedPrev = GENESIS;
						}
					} else {
						expectedPrev = tenantExpectedPrev.get(tenantKey);
					}
					if (!hashEquals(expectedPrev, row.getPrevHash())) {
						return tampered(row.getId(), tenantKey, "哈希链断裂（记录被删除或插入）", verified);
					}
					Map<String, Object> cryptoErr = verifyCrypto(row, tenantKey, verified);
					if (cryptoErr != null) {
						return cryptoErr;
					}
					tenantExpectedPrev.put(tenantKey, row.getRecordHash());
					verifiedTenants.add(tenantKey);
					verified++;
				} else {
					if (seenAnyTenantChained && !windowed) {
						return tampered(row.getId(), tenantKey, "哈希链断裂（记录被删除或插入）", verified);
					}
					if (singleTenantKey == null) {
						if (windowed && !seenLegacy) {
							globalExpectedPrev = row.getPrevHash();
						}
						seenLegacy = true;
						if (!hashEquals(globalExpectedPrev, row.getPrevHash())) {
							return tampered(row.getId(), tenantKey, "哈希链断裂（记录被删除或插入）", verified);
						}
					} else {
						seenLegacy = true;
					}
					Map<String, Object> cryptoErr = verifyCrypto(row, tenantKey, verified);
					if (cryptoErr != null) {
						return cryptoErr;
					}
					globalExpectedPrev = row.getRecordHash();
					tenantExpectedPrev.put(tenantKey, row.getRecordHash());
					verifiedTenants.add(tenantKey);
					verified++;
				}
			}
			if (windowed || batch.size() < VERIFY_BATCH_SIZE) {
				break;
			}
			cursor = batch.get(batch.size() - 1).getId();
		}

		Map<String, Object> ok = new LinkedHashMap<>();
		ok.put("valid", true);
		ok.put("verified", verified);
		ok.put("tenantCount", verifiedTenants.size());
		if (singleTenantKey != null) {
			ok.put("tenantId", singleTenantKey);
		}
		ok.put("message", I18n.get("审计链完整，共验签 {0} 条记录", verified));
		return ok;
	}

	private Map<String, Object> verifyCrypto(SysOperLog row, String tenantKey, int verified) {
		String recomputed = SmUtil.sm3(canonical(row) + "|" + row.getPrevHash());
		if (!hashEquals(recomputed, row.getRecordHash())) {
			return tampered(row.getId(), tenantKey, "记录内容被篡改", verified);
		}
		if (!Sm2Util.verifyHex(row.getRecordHash(), row.getSign())) {
			return tampered(row.getId(), tenantKey, "签名无效（记录被伪造）", verified);
		}
		return null;
	}

	private Map<String, Object> tampered(Object id, String tenantKey, String reason, int verified) {
		Map<String, Object> r = new LinkedHashMap<>();
		r.put("valid", false);
		r.put("tamperedId", id);
		r.put("tamperedTenantId", tenantKey);
		r.put("reason", I18n.translate(reason));
		r.put("verifiedBefore", verified);
		return r;
	}

	/** 参与哈希的规范字段（须与验签重算完全一致；不含 tenant_id / create_time，保持与历史记录 100% 兼容）。 */
	static String canonical(SysOperLog log) {
		return String.join("|",
			nz(log.getOperator()), nz(log.getIp()), nz(log.getRequestMethod()), nz(log.getRequestUri()),
			nz(log.getMethod()), nz(log.getParams()), String.valueOf(log.getStatus()), nz(log.getErrorMsg()));
	}

	private static String nz(String s) {
		return s == null ? "" : s;
	}

	private static boolean causedByTenant(Throwable e) {
		for (Throwable t = e; t != null; t = t.getCause()) {
			if (t instanceof TenantException) {
				return true;
			}
		}
		return false;
	}

	private static final class MyBatisFlexChainStore implements ChainStore {

		private static final String TABLE_TENANT_CHAIN = "sys_oper_log_tenant_chain";

		private final SysOperLogMapper operLogMapper;
		private final ParamLookupPort paramLookupPort;
		private final LogDataSourceRouter logRouter;
		private final TransactionTemplate tx;
		private final TransactionTemplate demoTx;

		private MyBatisFlexChainStore(SysOperLogMapper operLogMapper,
									  ParamLookupPort paramLookupPort,
									  PlatformTransactionManager txManager,
									  LogDataSourceRouter logRouter) {
			this.operLogMapper = operLogMapper;
			this.paramLookupPort = paramLookupPort;
			this.logRouter = logRouter;
			this.tx = new TransactionTemplate(txManager);
			this.demoTx = new TransactionTemplate(txManager);
			this.demoTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
		}

		@Override
		public TenantChainHead lockOrCreateTenantHead(String tenantKey) {
			String table = BizTables.of(TABLE_TENANT_CHAIN);
			SqlDialect dialect = DbDialects.current();
			Row row = selectHeadForUpdate(table, dialect, tenantKey);
			if (row == null) {
				insertTenantHeadIfAbsent(table, dialect, tenantKey);
				row = selectHeadForUpdate(table, dialect, tenantKey);
			}
			return toHead(row, tenantKey);
		}

		private Row selectHeadForUpdate(String table, SqlDialect dialect, String tenantKey) {
			String sql = dialect.sqlServerFamily()
				? "SELECT tenant_id, last_log_id, last_hash, chain_count, anchor_log_id, anchor_hash FROM "
					+ table + " WITH (UPDLOCK, ROWLOCK) WHERE tenant_id = ?"
				: "SELECT tenant_id, last_log_id, last_hash, chain_count, anchor_log_id, anchor_hash FROM "
					+ table + " WHERE tenant_id = ? FOR UPDATE";
			return TenantContext.ignore(() -> Db.selectOneBySql(sql, tenantKey));
		}

		private void insertTenantHeadIfAbsent(String table, SqlDialect dialect, String tenantKey) {
			TenantContext.ignore(() -> {
				if (dialect.postgresFamily()) {
					Db.updateBySql(
						"INSERT INTO " + table
							+ " (tenant_id, last_log_id, last_hash, chain_count, anchor_log_id, anchor_hash, update_time)"
							+ " VALUES (?, 0, '0', 0, 0, '0', CURRENT_TIMESTAMP)"
							+ " ON CONFLICT (tenant_id) DO NOTHING",
						tenantKey);
				} else if (dialect.mysqlFamily()) {
					Db.updateBySql(
						"INSERT IGNORE INTO " + table
							+ " (tenant_id, last_log_id, last_hash, chain_count, anchor_log_id, anchor_hash, update_time)"
							+ " VALUES (?, 0, '0', 0, 0, '0', CURRENT_TIMESTAMP)",
						tenantKey);
				} else if (dialect.oracleFamily()) {
					Db.updateBySql(
						"INSERT INTO " + table
							+ " (tenant_id, last_log_id, last_hash, chain_count, anchor_log_id, anchor_hash, update_time)"
							+ " SELECT ?, 0, '0', 0, 0, '0', CURRENT_TIMESTAMP FROM DUAL"
							+ " WHERE NOT EXISTS (SELECT 1 FROM " + table + " WHERE tenant_id = ?)",
						tenantKey, tenantKey);
				} else {
					Db.updateBySql(
						"INSERT INTO " + table
							+ " (tenant_id, last_log_id, last_hash, chain_count, anchor_log_id, anchor_hash, update_time)"
							+ " SELECT ?, 0, '0', 0, 0, '0', " + dialect.currentTimestamp()
							+ " WHERE NOT EXISTS (SELECT 1 FROM " + table + " WHERE tenant_id = ?)",
						tenantKey, tenantKey);
				}
				return null;
			});
		}

		@Override
		public int advanceTenantHead(String tenantKey, long newLogId, String newHash) {
			String table = BizTables.of(TABLE_TENANT_CHAIN);
			String nowExpr = DbDialects.current().currentTimestamp();
			return TenantContext.ignore(() -> Db.updateBySql(
				"UPDATE " + table
					+ " SET last_log_id = ?, last_hash = ?, chain_count = chain_count + 1, update_time = " + nowExpr
					+ " WHERE tenant_id = ?",
				newLogId, newHash, tenantKey));
		}

		@Override
		public TenantChainHead findTenantHead(String tenantKey) {
			String table = BizTables.of(TABLE_TENANT_CHAIN);
			Row row = TenantContext.ignore(() -> Db.selectOneBySql(
				"SELECT tenant_id, last_log_id, last_hash, chain_count, anchor_log_id, anchor_hash FROM "
					+ table + " WHERE tenant_id = ?",
				tenantKey));
			return row == null ? null : toHead(row, tenantKey);
		}

		@Override
		public Map<String, TenantChainHead> findAllTenantHeads() {
			String table = BizTables.of(TABLE_TENANT_CHAIN);
			List<Row> rows = TenantContext.ignore(() -> Db.selectListBySql(
				"SELECT tenant_id, last_log_id, last_hash, chain_count, anchor_log_id, anchor_hash FROM " + table));
			Map<String, TenantChainHead> map = new HashMap<>();
			if (rows != null) {
				for (Row row : rows) {
					Object tid = row.getIgnoreCase("tenant_id");
					if (tid != null) {
						String key = tid.toString();
						map.put(key, toHead(row, key));
					}
				}
			}
			return map;
		}

		@Override
		public void executeInTx(Runnable action) {
			tx.executeWithoutResult(status -> action.run());
		}

		@Override
		public void executeInDemoLogTx(Runnable action) {
			DataSourceKey.use(LogDataSourceRouter.LOG_DS_KEY, () -> demoTx.executeWithoutResult(status -> {
				TenantContext.ignore(() -> Db.updateBySql(DEMO_LOCK_TIMEOUT));
				action.run();
			}));
		}

		@Override
		public void insertLog(SysOperLog log, String rawTenant) {
			Runnable doInsert = () -> {
				try {
					if (rawTenant == null) {
						TenantContext.ignore(() -> {
							operLogMapper.insertSelective(log);
							return null;
						});
					} else {
						operLogMapper.insertSelective(log);
					}
				} catch (RuntimeException e) {
					if (!causedByTenant(e)) {
						throw e;
					}
					TenantContext.ignore(() -> {
						operLogMapper.insertSelective(log);
						return null;
					});
				}
			};
			if (logRouter != null && !logRouter.routed()) {
				logRouter.write(doInsert);
			} else {
				doInsert.run();
			}
		}

		@Override
		public List<SysOperLog> findRecentLogs(String tenantKey, int limit) {
			QueryWrapper q = tenantFilter(tenantKey).orderBy("id", false).limit(limit);
			List<SysOperLog> recent = new ArrayList<>(TenantContext.ignore(() -> operLogMapper.selectListByQuery(q)));
			Collections.reverse(recent);
			return recent;
		}

		@Override
		public List<SysOperLog> findLogsAfterId(String tenantKey, Long cursorId, int limit) {
			QueryWrapper q = tenantFilter(tenantKey)
				.gt("id", cursorId, cursorId != null)
				.orderBy("id", true)
				.limit(limit);
			return TenantContext.ignore(() -> operLogMapper.selectListByQuery(q));
		}

		@Override
		public String getLegacyChainAnchor() {
			return paramLookupPort == null ? null : paramLookupPort.getValue(MonitorConstants.PARAM_CHAIN_ANCHOR);
		}

		private static QueryWrapper tenantFilter(String tenantKey) {
			QueryWrapper q = QueryWrapper.create();
			if (tenantKey == null) {
				return q;
			}
			if (ANONYMOUS_TENANT_KEY.equals(tenantKey)) {
				return q.and("(tenant_id IS NULL OR tenant_id = '')");
			}
			return q.eq("tenant_id", tenantKey);
		}

		private static TenantChainHead toHead(Row row, String fallbackTenant) {
			if (row == null) {
				return new TenantChainHead(fallbackTenant, 0L, GENESIS, 0L, 0L, GENESIS);
			}
			String tid = strVal(row.getIgnoreCase("tenant_id"), fallbackTenant);
			long lastLogId = longVal(row.getIgnoreCase("last_log_id"));
			String lastHash = strVal(row.getIgnoreCase("last_hash"), GENESIS);
			long chainCount = longVal(row.getIgnoreCase("chain_count"));
			long anchorLogId = longVal(row.getIgnoreCase("anchor_log_id"));
			String anchorHash = strVal(row.getIgnoreCase("anchor_hash"), GENESIS);
			return new TenantChainHead(tid, lastLogId, lastHash, chainCount, anchorLogId, anchorHash);
		}

		private static long longVal(Object raw) {
			if (raw instanceof Number n) {
				return n.longValue();
			}
			if (raw instanceof String s && !s.isBlank()) {
				try {
					return Long.parseLong(s.trim());
				} catch (NumberFormatException ignored) {
					return 0L;
				}
			}
			return 0L;
		}

		private static String strVal(Object raw, String fallback) {
			if (raw == null) {
				return fallback;
			}
			String s = raw.toString();
			return s.isBlank() ? fallback : s;
		}
	}
}
