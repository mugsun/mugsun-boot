package com.mugsun.boot.monitor;

import com.mugsun.boot.common.constant.MonitorConstants;
import com.mugsun.boot.config.BizTables;
import com.mugsun.boot.gen.DbDialects;
import com.mugsun.boot.log.spi.LogCleanPort;
import com.mugsun.boot.system.service.ParamService;
import com.mybatisflex.core.row.Db;
import com.mybatisflex.core.row.Row;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 日志与流水保留期本地分批短事务清理实现：
 * <ol>
 *   <li>每次按主键 {@code id} 分批（{@value #BATCH_SIZE} 行/批、单轮封顶 {@value #MAX_BATCHES} 批），
 *       每批在独立 {@code REQUIRES_NEW} 短事务内提交，批间让出 {@value #DEFAULT_BATCH_PAUSE_MS}ms，
 *       杜绝千万级日志单事务无上限 {@code DELETE} 引发的长锁表、WAL 突增与主从延迟飙升；</li>
 *   <li>覆盖全部 10 张高增长日志与流水表（{@code sys_api_log} / {@code sys_error_log} / {@code sys_oper_log} /
 *       {@code sys_login_log} / {@code sys_usual_log} / {@code sys_data_audit} / {@code sys_api_key_log} /
 *       {@code sys_oauth_log} / {@code sys_rate_limit_log} / {@code sys_notify_record}）；</li>
 *   <li>{@code sys_oper_log} 删除严格收敛在哈希链边界锚点内：全清推进到目标锚点，提前命中 {@code MAX_BATCHES}
 *       封顶时仅推进到实际已删最大 id 的锚点，绝不制造假断链。</li>
 * </ol>
 */
@Service
public class LocalLogCleanPort implements LogCleanPort {

	private static final Logger log = LoggerFactory.getLogger(LocalLogCleanPort.class);

	public static final int BATCH_SIZE = 2_000;
	public static final int MAX_BATCHES = 500;
	private static final long DEFAULT_BATCH_PAUSE_MS = 50L;

	record OperAnchor(long id, String recordHash) {
	}

	interface BatchDbOps {
		OperAnchor findOperAnchor(LocalDateTime operDeadline);

		OperAnchor findOperAnchorUpTo(LocalDateTime operDeadline, long maxId);

		List<Long> selectExpiredIds(String table, String timeColumn, LocalDateTime deadline,
									Long maxIdInclusive, int limit);

		int deleteByIdsInNewTx(String table, List<Long> ids);
	}

	private enum CleanTarget {
		API_LOG("apiLog", "sys_api_log", "create_time", false),
		ERROR_LOG("errorLog", "sys_error_log", "create_time", false),
		LOGIN_LOG("loginLog", "sys_login_log", "login_time", true),
		USUAL_LOG("usualLog", "sys_usual_log", "create_time", false),
		DATA_AUDIT("dataAudit", "sys_data_audit", "create_time", true),
		API_KEY_LOG("apiKeyLog", "sys_api_key_log", "create_time", false),
		OAUTH_LOG("oauthLog", "sys_oauth_log", "create_time", false),
		RATE_LIMIT_LOG("rateLimitLog", "sys_rate_limit_log", "create_time", false),
		NOTIFY_RECORD("notifyRecord", "sys_notify_record", "create_time", false);

		final String resultKey;
		final String table;
		final String timeColumn;
		final boolean auditRetention;

		CleanTarget(String resultKey, String table, String timeColumn, boolean auditRetention) {
			this.resultKey = resultKey;
			this.table = table;
			this.timeColumn = timeColumn;
			this.auditRetention = auditRetention;
		}
	}

	private final ParamService paramService;
	private final BatchDbOps dbOps;
	private final LogPartitionManager partitionManager;
	private final int batchSize;
	private final int maxBatches;
	private final long batchPauseMs;

	@Autowired
	public LocalLogCleanPort(ParamService paramService,
							 ObjectProvider<PlatformTransactionManager> txManagerProvider,
							 ObjectProvider<LogPartitionManager> partitionManagerProvider) {
		this(paramService,
			new MyBatisFlexBatchDbOps(txManagerProvider == null ? null : txManagerProvider.getIfAvailable()),
			partitionManagerProvider == null ? null : partitionManagerProvider.getIfAvailable(),
			BATCH_SIZE, MAX_BATCHES, DEFAULT_BATCH_PAUSE_MS);
	}

	public LocalLogCleanPort(ParamService paramService) {
		this(paramService, new MyBatisFlexBatchDbOps(null), null, BATCH_SIZE, MAX_BATCHES, DEFAULT_BATCH_PAUSE_MS);
	}

	LocalLogCleanPort(ParamService paramService, BatchDbOps dbOps, int batchSize, int maxBatches, long batchPauseMs) {
		this(paramService, dbOps, null, batchSize, maxBatches, batchPauseMs);
	}

	LocalLogCleanPort(ParamService paramService, BatchDbOps dbOps, LogPartitionManager partitionManager,
					  int batchSize, int maxBatches, long batchPauseMs) {
		this.paramService = paramService;
		this.dbOps = dbOps;
		this.partitionManager = partitionManager;
		this.batchSize = Math.max(1, batchSize);
		this.maxBatches = Math.max(1, maxBatches);
		this.batchPauseMs = Math.max(0L, batchPauseMs);
	}

	@Override
	public Map<String, Integer> cleanExpired(int apiErrorRetentionDays, int operRetentionDays) {
		LocalDateTime deadline = LocalDateTime.now().minusDays(apiErrorRetentionDays);
		LocalDateTime operDeadline = LocalDateTime.now().minusDays(operRetentionDays);
		Map<String, Integer> counts = new LinkedHashMap<>();

		counts.put(CleanTarget.API_LOG.resultKey,
			cleanTableInBatches(CleanTarget.API_LOG.table, CleanTarget.API_LOG.timeColumn, deadline));
		counts.put(CleanTarget.ERROR_LOG.resultKey,
			cleanTableInBatches(CleanTarget.ERROR_LOG.table, CleanTarget.ERROR_LOG.timeColumn, deadline));
		counts.put("operLog", cleanOperLogWithAnchor(operDeadline));

		for (CleanTarget target : CleanTarget.values()) {
			if (target == CleanTarget.API_LOG || target == CleanTarget.ERROR_LOG) {
				continue;
			}
			LocalDateTime targetDeadline = target.auditRetention ? operDeadline : deadline;
			counts.put(target.resultKey, cleanTableInBatches(target.table, target.timeColumn, targetDeadline));
		}
		return counts;
	}

	private int cleanTableInBatches(String table, String timeColumn, LocalDateTime deadline) {
		if (partitionManager != null && partitionManager.isEnabled()) {
			LogPartitionManager.DropResult drop = partitionManager.dropExpiredPartitions(table, deadline);
			if (drop.partitioned()) {
				return (int) Math.min(Integer.MAX_VALUE, drop.estimatedRowsDropped());
			}
		}
		int totalDeleted = 0;
		for (int batch = 0; batch < maxBatches; batch++) {
			List<Long> ids = dbOps.selectExpiredIds(table, timeColumn, deadline, null, batchSize);
			if (ids == null || ids.isEmpty()) {
				break;
			}
			int deleted = dbOps.deleteByIdsInNewTx(table, ids);
			totalDeleted += deleted;
			if (deleted <= 0 || ids.size() < batchSize) {
				break;
			}
			if (batch + 1 < maxBatches && !pauseQuietly()) {
				break;
			}
		}
		return totalDeleted;
	}

	private int cleanOperLogWithAnchor(LocalDateTime operDeadline) {
		if (partitionManager != null && partitionManager.isEnabled()) {
			LogPartitionManager.DropResult drop = partitionManager.dropExpiredPartitions(LogPartitionManager.TABLE_OPER_LOG, operDeadline);
			if (drop.partitioned()) {
				return (int) Math.min(Integer.MAX_VALUE, drop.estimatedRowsDropped());
			}
		}
		OperAnchor targetAnchor = dbOps.findOperAnchor(operDeadline);
		Long maxIdInclusive = targetAnchor == null ? null : targetAnchor.id();
		int totalDeleted = 0;
		OperAnchor effectiveAnchor = null;
		boolean exhausted = false;

		for (int batch = 0; batch < maxBatches; batch++) {
			List<Long> ids = dbOps.selectExpiredIds("sys_oper_log", "create_time", operDeadline, maxIdInclusive, batchSize);
			if (ids == null || ids.isEmpty()) {
				exhausted = true;
				break;
			}
			boolean isFinalAllowedBatch = (batch + 1 == maxBatches) && ids.size() == batchSize;
			OperAnchor batchBoundaryAnchor = null;
			if (isFinalAllowedBatch && targetAnchor != null) {
				long batchMaxId = ids.get(ids.size() - 1);
				if (batchMaxId < targetAnchor.id()) {
					// 在删除最后一批之前记录该批次内的最大哈希锚点，避免提前封顶时跳过未删行造成假断链
					batchBoundaryAnchor = dbOps.findOperAnchorUpTo(operDeadline, batchMaxId);
				}
			}
			int deleted = dbOps.deleteByIdsInNewTx("sys_oper_log", ids);
			totalDeleted += deleted;
			if (deleted > 0 && batchBoundaryAnchor != null) {
				effectiveAnchor = batchBoundaryAnchor;
			}
			if (deleted <= 0 || ids.size() < batchSize) {
				exhausted = true;
				break;
			}
			if (batch + 1 < maxBatches && !pauseQuietly()) {
				break;
			}
		}

		if (totalDeleted > 0 && targetAnchor != null) {
			OperAnchor toSave = exhausted ? targetAnchor : effectiveAnchor;
			if (toSave != null && toSave.recordHash() != null) {
				paramService.setValue(MonitorConstants.PARAM_CHAIN_ANCHOR,
					toSave.id() + ":" + toSave.recordHash());
			}
		}
		return totalDeleted;
	}

	private boolean pauseQuietly() {
		if (batchPauseMs <= 0) {
			return true;
		}
		try {
			Thread.sleep(batchPauseMs);
			return true;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		}
	}

	private static final class MyBatisFlexBatchDbOps implements BatchDbOps {

		private final TransactionTemplate requiresNewTx;

		private MyBatisFlexBatchDbOps(PlatformTransactionManager txManager) {
			if (txManager != null) {
				TransactionTemplate tpl = new TransactionTemplate(txManager);
				tpl.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
				this.requiresNewTx = tpl;
			} else {
				this.requiresNewTx = null;
			}
		}

		@Override
		public OperAnchor findOperAnchor(LocalDateTime operDeadline) {
			Row row = Db.selectOneBySql(
				"SELECT id, record_hash FROM " + BizTables.of("sys_oper_log")
					+ " WHERE create_time < ? AND record_hash IS NOT NULL "
					+ "ORDER BY id DESC" + DbDialects.current().limitOne(),
				operDeadline);
			return toAnchor(row);
		}

		@Override
		public OperAnchor findOperAnchorUpTo(LocalDateTime operDeadline, long maxId) {
			Row row = Db.selectOneBySql(
				"SELECT id, record_hash FROM " + BizTables.of("sys_oper_log")
					+ " WHERE create_time < ? AND id <= ? AND record_hash IS NOT NULL "
					+ "ORDER BY id DESC" + DbDialects.current().limitOne(),
				operDeadline, maxId);
			return toAnchor(row);
		}

		@Override
		public List<Long> selectExpiredIds(String table, String timeColumn, LocalDateTime deadline,
										   Long maxIdInclusive, int limit) {
			List<Row> rows;
			if (maxIdInclusive != null) {
				rows = Db.selectListBySql(
					"SELECT id FROM " + BizTables.of(table)
						+ " WHERE " + timeColumn + " < ? AND id <= ? ORDER BY id ASC"
						+ DbDialects.current().limit(limit),
					deadline, maxIdInclusive);
			} else {
				rows = Db.selectListBySql(
					"SELECT id FROM " + BizTables.of(table)
						+ " WHERE " + timeColumn + " < ? ORDER BY id ASC"
						+ DbDialects.current().limit(limit),
					deadline);
			}
			List<Long> ids = new ArrayList<>(rows.size());
			for (Row row : rows) {
				Long id = rowId(row);
				if (id != null) {
					ids.add(id);
				}
			}
			return ids;
		}

		@Override
		public int deleteByIdsInNewTx(String table, List<Long> ids) {
			if (ids == null || ids.isEmpty()) {
				return 0;
			}
			String placeholders = ids.stream().map(x -> "?").collect(Collectors.joining(","));
			String sql = "DELETE FROM " + BizTables.of(table) + " WHERE id IN (" + placeholders + ")";
			Object[] args = ids.toArray();
			if (requiresNewTx == null) {
				return Db.deleteBySql(sql, args);
			}
			Integer deleted = requiresNewTx.execute(status -> Db.deleteBySql(sql, args));
			return deleted == null ? 0 : deleted;
		}

		private static OperAnchor toAnchor(Row row) {
			if (row == null) {
				return null;
			}
			Long id = rowId(row);
			Object hashObj = row.getIgnoreCase("record_hash");
			String hash = hashObj == null ? null : hashObj.toString();
			if (id == null || hash == null) {
				return null;
			}
			return new OperAnchor(id, hash);
		}

		private static Long rowId(Row row) {
			Object raw = row.getIgnoreCase("id");
			if (raw instanceof Number n) {
				return n.longValue();
			}
			if (raw instanceof String s && !s.isBlank()) {
				try {
					return Long.parseLong(s.trim());
				} catch (NumberFormatException ignored) {
					log.debug("忽略非数字主键行");
				}
			}
			return null;
		}
	}
}
