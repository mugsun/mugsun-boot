package com.mugsun.boot.monitor;

import com.mugsun.boot.common.constant.MonitorConstants;
import com.mugsun.boot.config.BizTables;
import com.mugsun.boot.system.service.ParamService;
import com.mugsun.boot.tenant.TenantContext;
import com.mybatisflex.core.FlexGlobalConfig;
import com.mybatisflex.core.dialect.DbType;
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

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 千万级 PostgreSQL 日志表按月分区运维引擎：
 * <ol>
 *   <li>自动探测目标库是否为 PostgreSQL 且目标日志表为声明式分区表（{@code pg_class.relkind = 'p'}）；
 *       普通表或 MySQL/DM8/openGauss/Oracle/SQL Server 一律返回未分区，由 {@link LocalLogCleanPort} 无缝降级至
 *       2,000 行短事务分批删除，零侵入、不破坏不可变 {@code V1__baseline.sql}；</li>
 *   <li>预建窗口：启动与月度维护自动幂等预建当月 + 未来 {@code prebuildMonths}（默认 3）个月度分区
 *       （{@code CREATE TABLE IF NOT EXISTS ... PARTITION OF ... FOR VALUES FROM (...) TO (...)}），
 *       若存在 {@code <table>_default} 兜底分区溢出切片则同事务安全撤离并回写；</li>
 *   <li>保留期清理：对整体早于截止线的过期整月分区执行原子 {@code DETACH PARTITION} + {@code DROP TABLE}
 *       毫秒级回收空间；对 {@code sys_oper_log} 在删分区前强制先提取并持久化每租户最新哈希锚点至
 *       {@code sys_oper_log_tenant_chain}（及全局兼容锚点），锚点落库失败则 fail-closed 中止删表，严禁断链。</li>
 * </ol>
 */
@Service
public class LogPartitionManager {

	private static final Logger log = LoggerFactory.getLogger(LogPartitionManager.class);

	public static final String TABLE_OPER_LOG = "sys_oper_log";
	private static final DateTimeFormatter PART_MONTH_FMT = DateTimeFormatter.ofPattern("yyyy_MM");
	private static final Pattern SAFE_TABLE_NAME = Pattern.compile("^[a-z][a-z0-9_]{1,40}$");
	private static final Pattern MONTH_SUFFIX = Pattern.compile("^(\\d{4})_(\\d{2})$");

	/** 受管高增长日志表白名单（表名 → 分区时间列）；严格白名单防 SQL 注入 */
	public static final Map<String, String> MANAGED_TABLES;

	static {
		Map<String, String> m = new LinkedHashMap<>();
		m.put("sys_api_log", "create_time");
		m.put("sys_error_log", "create_time");
		m.put(TABLE_OPER_LOG, "create_time");
		m.put("sys_login_log", "login_time");
		m.put("sys_usual_log", "create_time");
		m.put("sys_data_audit", "create_time");
		m.put("sys_api_key_log", "create_time");
		m.put("sys_oauth_log", "create_time");
		m.put("sys_rate_limit_log", "create_time");
		m.put("sys_notify_record", "create_time");
		MANAGED_TABLES = Collections.unmodifiableMap(m);
	}

	public record TenantPartitionAnchor(String tenantKey, long maxLogId, String recordHash) {
	}

	public record DropResult(boolean partitioned, int droppedPartitions, long estimatedRowsDropped,
							 List<String> droppedNames) {
		public static DropResult notPartitioned() {
			return new DropResult(false, 0, 0L, List.of());
		}
	}

	interface PartitionDbOps {
		boolean isPostgreSql();

		/** 查询目标表 pg_class.relkind（'p'=原生分区表，'r'=普通表，null=不存在） */
		String findRelkind(String table);

		boolean tableExists(String tableName);

		void createMonthPartition(String parentTable, String timeColumn, String partitionName,
								  LocalDate startInclusive, LocalDate endExclusive);

		List<String> listChildPartitions(String parentTable);

		List<String> listOrphanPartitionTables(String parentTable);

		long estimateTableRows(String partitionName);

		List<TenantPartitionAnchor> findLatestOperAnchorsInPartition(String partitionName);

		void persistTenantAnchor(String tenantKey, long maxLogId, String recordHash);

		void detachAndDropPartition(String parentTable, String partitionName);

		void dropOrphanPartition(String partitionName);
	}

	private final LogPartitionProperties properties;
	private final ParamService paramService;
	private final PartitionDbOps dbOps;

	@Autowired
	public LogPartitionManager(LogPartitionProperties properties,
							   ObjectProvider<ParamService> paramServiceProvider,
							   ObjectProvider<PlatformTransactionManager> txManagerProvider) {
		this(properties,
			paramServiceProvider == null ? null : paramServiceProvider.getIfAvailable(),
			new PostgresPartitionDbOps(txManagerProvider == null ? null : txManagerProvider.getIfAvailable()));
	}

	LogPartitionManager(LogPartitionProperties properties, ParamService paramService, PartitionDbOps dbOps) {
		this.properties = properties;
		this.paramService = paramService;
		this.dbOps = dbOps;
	}

	public boolean isEnabled() {
		return properties != null && properties.isEnabled();
	}

	/** 校验受管日志表白名单（不合法一律抛出，杜绝标识符注入） */
	public static String validateTableName(String table) {
		if (table == null || !SAFE_TABLE_NAME.matcher(table).matches() || !MANAGED_TABLES.containsKey(table)) {
			throw new IllegalArgumentException("不受支持的日志分区表名：" + table);
		}
		return table;
	}

	/** 生成合法月分区物理名：{@code <parentTable>_yyyy_MM} */
	public static String buildPartitionName(String parentTable, YearMonth month) {
		String safeTable = validateTableName(parentTable);
		if (month == null) {
			throw new IllegalArgumentException("分区月份不能为空");
		}
		if (month.getYear() < 2000 || month.getYear() > 2199) {
			throw new IllegalArgumentException("分区年份越界：" + month.getYear());
		}
		return safeTable + "_" + month.format(PART_MONTH_FMT);
	}

	/**
	 * 严格解析并校验月分区名，拦截一切非白名单后缀或 SQL 注入负载。
	 *
	 * @return 合法时返回对应 {@link YearMonth}，否则返回 {@code null}
	 */
	public static YearMonth parsePartitionMonth(String parentTable, String rawPartitionName) {
		if (parentTable == null || rawPartitionName == null || !MANAGED_TABLES.containsKey(parentTable)) {
			return null;
		}
		String name = stripSchema(rawPartitionName);
		String prefix = parentTable + "_";
		if (!name.startsWith(prefix)) {
			return null;
		}
		String suffix = name.substring(prefix.length());
		Matcher m = MONTH_SUFFIX.matcher(suffix);
		if (!m.matches()) {
			return null;
		}
		int year = Integer.parseInt(m.group(1));
		int month = Integer.parseInt(m.group(2));
		if (year < 2000 || year > 2199 || month < 1 || month > 12) {
			return null;
		}
		return YearMonth.of(year, month);
	}

	/** 计算需预建的连续月度窗口：当月 + 未来 {@code prebuildMonths} 个月 */
	public static List<YearMonth> upcomingMonths(YearMonth baseMonth, int prebuildMonths) {
		if (baseMonth == null) {
			throw new IllegalArgumentException("基准月份不能为空");
		}
		int ahead = Math.max(1, Math.min(12, prebuildMonths));
		List<YearMonth> months = new ArrayList<>(ahead + 1);
		for (int i = 0; i <= ahead; i++) {
			months.add(baseMonth.plusMonths(i));
		}
		return months;
	}

	/** 判断整月分区是否已彻底过期：分区上界（次月 1 日）&lt;= 截止日期方可整表 DROP */
	public static boolean isExpiredMonth(YearMonth partitionMonth, LocalDate cutoffDate) {
		if (partitionMonth == null || cutoffDate == null) {
			return false;
		}
		LocalDate monthEndExclusive = partitionMonth.plusMonths(1).atDay(1);
		return !monthEndExclusive.isAfter(cutoffDate);
	}

	/** 自动探测目标日志表是否为 PostgreSQL 原生分区表（{@code relkind = 'p'}） */
	public boolean isPartitionedTable(String table) {
		if (!isEnabled() || table == null || !MANAGED_TABLES.containsKey(table)) {
			return false;
		}
		if (!dbOps.isPostgreSql()) {
			return false;
		}
		return "p".equalsIgnoreCase(dbOps.findRelkind(table));
	}

	/**
	 * 扫描全部受管日志表：对 PG 原生分区表预建当月 + 未来 {@code prebuildMonths}（默认 3）个月分区；
	 * 普通表或非 PG 数据库自动跳过。
	 *
	 * @return 按表汇总的新建分区数（仅包含 PG 分区表）
	 */
	public Map<String, Integer> prebuildUpcomingPartitions(YearMonth baseMonth) {
		if (!isEnabled() || !dbOps.isPostgreSql()) {
			return Map.of();
		}
		List<YearMonth> months = upcomingMonths(baseMonth, properties.getPrebuildMonths());
		Map<String, Integer> createdByTable = new LinkedHashMap<>();
		for (Map.Entry<String, String> entry : MANAGED_TABLES.entrySet()) {
			String table = entry.getKey();
			String timeColumn = entry.getValue();
			if (!"p".equalsIgnoreCase(dbOps.findRelkind(table))) {
				continue;
			}
			int created = 0;
			for (YearMonth ym : months) {
				String partName = buildPartitionName(table, ym);
				if (dbOps.tableExists(partName)) {
					continue;
				}
				LocalDate start = ym.atDay(1);
				LocalDate end = ym.plusMonths(1).atDay(1);
				dbOps.createMonthPartition(table, timeColumn, partName, start, end);
				created++;
				log.info("PG 日志月度分区已预建：{} [{} .. {})", partName, start, end);
			}
			createdByTable.put(table, created);
		}
		return createdByTable;
	}

	/**
	 * 清理指定日志表的过期整月分区：
	 * <ul>
	 *   <li>非 PG 或非分区表（{@code relkind != 'p'}）直接返回 {@link DropResult#notPartitioned()}，交调用方回退分批 DELETE；</li>
	 *   <li>对 {@code sys_oper_log} 在删表前强制提取并持久化该分区内每租户最新哈希锚点，严防删旧分区导致审计断链。</li>
	 * </ul>
	 */
	public DropResult dropExpiredPartitions(String table, LocalDateTime deadline) {
		String safeTable = validateTableName(table);
		if (deadline == null || !isPartitionedTable(safeTable)) {
			return DropResult.notPartitioned();
		}
		LocalDate cutoffDate = deadline.toLocalDate();
		List<PartitionCandidate> expiredChildren = collectExpiredCandidates(safeTable, dbOps.listChildPartitions(safeTable), cutoffDate);
		List<PartitionCandidate> expiredOrphans = collectExpiredCandidates(safeTable, dbOps.listOrphanPartitionTables(safeTable), cutoffDate);

		List<String> droppedNames = new ArrayList<>();
		long estimatedRows = 0L;
		TenantPartitionAnchor maxGlobalOperAnchor = null;

		for (PartitionCandidate cand : expiredChildren) {
			if (TABLE_OPER_LOG.equals(safeTable)) {
				maxGlobalOperAnchor = preserveOperLogAnchorsBeforeDrop(cand.name(), maxGlobalOperAnchor);
			}
			long rows = Math.max(0L, dbOps.estimateTableRows(cand.name()));
			dbOps.detachAndDropPartition(safeTable, cand.name());
			estimatedRows += rows;
			droppedNames.add(cand.name());
			log.info("PG 过期日志分区已毫秒级回收：{}（估算 {} 行，截止线 {}）", cand.name(), rows, cutoffDate);
		}

		for (PartitionCandidate orphan : expiredOrphans) {
			if (TABLE_OPER_LOG.equals(safeTable)) {
				maxGlobalOperAnchor = preserveOperLogAnchorsBeforeDrop(orphan.name(), maxGlobalOperAnchor);
			}
			long rows = Math.max(0L, dbOps.estimateTableRows(orphan.name()));
			dbOps.dropOrphanPartition(orphan.name());
			estimatedRows += rows;
			droppedNames.add(orphan.name());
			log.info("PG 过期孤儿日志分区已回收：{}（估算 {} 行，截止线 {}）", orphan.name(), rows, cutoffDate);
		}

		if (TABLE_OPER_LOG.equals(safeTable) && maxGlobalOperAnchor != null && paramService != null) {
			paramService.setValue(MonitorConstants.PARAM_CHAIN_ANCHOR,
				maxGlobalOperAnchor.maxLogId() + ":" + maxGlobalOperAnchor.recordHash());
		}
		return new DropResult(true, droppedNames.size(), estimatedRows, Collections.unmodifiableList(droppedNames));
	}

	private TenantPartitionAnchor preserveOperLogAnchorsBeforeDrop(String partitionName,
																   TenantPartitionAnchor currentGlobalMax) {
		List<TenantPartitionAnchor> anchors = dbOps.findLatestOperAnchorsInPartition(partitionName);
		TenantPartitionAnchor globalMax = currentGlobalMax;
		if (anchors == null || anchors.isEmpty()) {
			return globalMax;
		}
		for (TenantPartitionAnchor anchor : anchors) {
			if (anchor == null || anchor.tenantKey() == null || anchor.tenantKey().isBlank()
				|| anchor.maxLogId() <= 0 || anchor.recordHash() == null || anchor.recordHash().isBlank()) {
				throw new IllegalStateException("操作日志分区 " + partitionName + " 存在无效哈希锚点，拒绝删表以防断链");
			}
			dbOps.persistTenantAnchor(anchor.tenantKey(), anchor.maxLogId(), anchor.recordHash());
			if (globalMax == null || anchor.maxLogId() > globalMax.maxLogId()) {
				globalMax = anchor;
			}
		}
		return globalMax;
	}

	private List<PartitionCandidate> collectExpiredCandidates(String parentTable, List<String> rawNames, LocalDate cutoffDate) {
		if (rawNames == null || rawNames.isEmpty()) {
			return List.of();
		}
		List<PartitionCandidate> expired = new ArrayList<>();
		for (String raw : rawNames) {
			String cleanName = stripSchema(raw);
			YearMonth ym = parsePartitionMonth(parentTable, cleanName);
			if (ym == null) {
				continue;
			}
			if (isExpiredMonth(ym, cutoffDate)) {
				expired.add(new PartitionCandidate(cleanName, ym));
			}
		}
		expired.sort(Comparator.comparing(PartitionCandidate::month));
		return expired;
	}

	private static final Pattern SAFE_SCHEMA_NAME = Pattern.compile("^(?:[a-zA-Z_][a-zA-Z0-9_]*|\"[a-zA-Z_][a-zA-Z0-9_]*\")$");

	private static String stripSchema(String raw) {
		if (raw == null) {
			return "";
		}
		String trimmed = raw.trim();
		String tablePart = trimmed;
		int dot = trimmed.indexOf('.');
		if (dot >= 0) {
			if (trimmed.indexOf('.', dot + 1) >= 0) {
				return "";
			}
			String schemaPart = trimmed.substring(0, dot);
			if (!SAFE_SCHEMA_NAME.matcher(schemaPart).matches()) {
				return "";
			}
			tablePart = trimmed.substring(dot + 1);
		}
		if (tablePart.length() >= 2 && tablePart.startsWith("\"") && tablePart.endsWith("\"")) {
			tablePart = tablePart.substring(1, tablePart.length() - 1);
		}
		return tablePart;
	}

	private record PartitionCandidate(String name, YearMonth month) {
	}

	private static final class PostgresPartitionDbOps implements PartitionDbOps {

		private final TransactionTemplate requiresNewTx;

		private PostgresPartitionDbOps(PlatformTransactionManager txManager) {
			if (txManager != null) {
				TransactionTemplate tpl = new TransactionTemplate(txManager);
				tpl.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
				this.requiresNewTx = tpl;
			} else {
				this.requiresNewTx = null;
			}
		}

		@Override
		public boolean isPostgreSql() {
			try {
				DbType dbType = FlexGlobalConfig.getDefaultConfig().getDbType();
				return dbType == DbType.POSTGRE_SQL;
			} catch (Exception e) {
				return false;
			}
		}

		@Override
		public String findRelkind(String table) {
			String safeTable = validateTableName(table);
			Row row = TenantContext.ignore(() -> Db.selectOneBySql(
				"SELECT c.relkind::text AS relkind FROM pg_class c "
					+ "JOIN pg_namespace n ON n.oid = c.relnamespace "
					+ "WHERE n.nspname = current_schema() AND c.relname = ?",
				safeTable));
			if (row == null) {
				return null;
			}
			Object v = row.getIgnoreCase("relkind");
			return v == null ? null : v.toString();
		}

		@Override
		public boolean tableExists(String tableName) {
			Row row = TenantContext.ignore(() -> Db.selectOneBySql(
				"SELECT count(*) AS cnt FROM pg_class c "
					+ "JOIN pg_namespace n ON n.oid = c.relnamespace "
					+ "WHERE n.nspname = current_schema() AND c.relname = ?",
				tableName));
			return row != null && longVal(row.getIgnoreCase("cnt")) > 0;
		}

		@Override
		public void createMonthPartition(String parentTable, String timeColumn, String partitionName,
										 LocalDate startInclusive, LocalDate endExclusive) {
			String safeParent = validateTableName(parentTable);
			if (parsePartitionMonth(safeParent, partitionName) == null) {
				throw new IllegalArgumentException("非法分区表名：" + partitionName);
			}
			String safeCol = MANAGED_TABLES.get(safeParent);
			String defaultPart = safeParent + "_default";
			String from = startInclusive.toString();
			String to = endExclusive.toString();
			runInTx(() -> {
				if (tableExists(partitionName)) {
					return;
				}
				boolean hasDefault = tableExists(defaultPart);
				int moved = 0;
				String evac = "_evac_" + partitionName;
				if (hasDefault) {
					Db.updateBySql("CREATE TEMP TABLE \"" + evac + "\" ON COMMIT DROP AS "
						+ "SELECT * FROM \"" + defaultPart + "\" "
						+ "WHERE " + safeCol + " >= TIMESTAMP '" + from + " 00:00:00' "
						+ "AND " + safeCol + " < TIMESTAMP '" + to + " 00:00:00'");
					Row cntRow = Db.selectOneBySql("SELECT count(*) AS cnt FROM \"" + evac + "\"");
					moved = cntRow == null ? 0 : (int) longVal(cntRow.getIgnoreCase("cnt"));
					if (moved > 0) {
						Db.updateBySql("DELETE FROM \"" + defaultPart + "\" "
							+ "WHERE " + safeCol + " >= TIMESTAMP '" + from + " 00:00:00' "
							+ "AND " + safeCol + " < TIMESTAMP '" + to + " 00:00:00'");
					}
				}
				Db.updateBySql("CREATE TABLE IF NOT EXISTS \"" + partitionName + "\" PARTITION OF " + safeParent
					+ " FOR VALUES FROM ('" + from + " 00:00:00') TO ('" + to + " 00:00:00')");
				if (moved > 0) {
					Db.updateBySql("INSERT INTO " + safeParent + " SELECT * FROM \"" + evac + "\"");
				}
			});
		}

		@Override
		public List<String> listChildPartitions(String parentTable) {
			String safeParent = validateTableName(parentTable);
			List<Row> rows = TenantContext.ignore(() -> Db.selectListBySql(
				"SELECT c.relname AS name FROM pg_inherits i "
					+ "JOIN pg_class p ON p.oid = i.inhparent "
					+ "JOIN pg_namespace pn ON pn.oid = p.relnamespace "
					+ "JOIN pg_class c ON c.oid = i.inhrelid "
					+ "WHERE pn.nspname = current_schema() AND p.relname = ?",
				safeParent));
			return extractNames(rows);
		}

		@Override
		public List<String> listOrphanPartitionTables(String parentTable) {
			String safeParent = validateTableName(parentTable);
			List<Row> rows = TenantContext.ignore(() -> Db.selectListBySql(
				"SELECT c.relname AS name FROM pg_class c "
					+ "JOIN pg_namespace n ON n.oid = c.relnamespace "
					+ "WHERE n.nspname = current_schema() AND c.relkind = 'r' "
					+ "AND c.oid NOT IN (SELECT inhrelid FROM pg_inherits) "
					+ "AND c.relname LIKE ? AND c.relname <> ?",
				safeParent + "_%", safeParent + "_default"));
			return extractNames(rows);
		}

		@Override
		public long estimateTableRows(String partitionName) {
			Row row = TenantContext.ignore(() -> Db.selectOneBySql(
				"SELECT GREATEST(c.reltuples::bigint, 0) AS est FROM pg_class c "
					+ "JOIN pg_namespace n ON n.oid = c.relnamespace "
					+ "WHERE n.nspname = current_schema() AND c.relname = ?",
				partitionName));
			return row == null ? 0L : longVal(row.getIgnoreCase("est"));
		}

		@Override
		public List<TenantPartitionAnchor> findLatestOperAnchorsInPartition(String partitionName) {
			if (parsePartitionMonth(TABLE_OPER_LOG, partitionName) == null) {
				throw new IllegalArgumentException("非法操作日志分区名：" + partitionName);
			}
			List<Row> rows = TenantContext.ignore(() -> Db.selectListBySql(
				"SELECT DISTINCT ON (COALESCE(NULLIF(tenant_id, ''), '__ANON__')) "
					+ "COALESCE(NULLIF(tenant_id, ''), '__ANON__') AS tenant_key, id, record_hash "
					+ "FROM \"" + partitionName + "\" "
					+ "WHERE record_hash IS NOT NULL "
					+ "ORDER BY COALESCE(NULLIF(tenant_id, ''), '__ANON__'), id DESC"));
			if (rows == null || rows.isEmpty()) {
				return List.of();
			}
			List<TenantPartitionAnchor> out = new ArrayList<>(rows.size());
			for (Row row : rows) {
				Object tk = row.getIgnoreCase("tenant_key");
				long id = longVal(row.getIgnoreCase("id"));
				Object hash = row.getIgnoreCase("record_hash");
				out.add(new TenantPartitionAnchor(
					tk == null ? null : tk.toString(),
					id,
					hash == null ? null : hash.toString()));
			}
			return out;
		}

		@Override
		public void persistTenantAnchor(String tenantKey, long maxLogId, String recordHash) {
			String chainTable = BizTables.of("sys_oper_log_tenant_chain");
			runInTx(() -> Db.updateBySql(
				"INSERT INTO " + chainTable
					+ " (tenant_id, last_log_id, last_hash, chain_count, anchor_log_id, anchor_hash, update_time) "
					+ "VALUES (?, ?, ?, 0, ?, ?, CURRENT_TIMESTAMP) "
					+ "ON CONFLICT (tenant_id) DO UPDATE SET "
					+ "anchor_log_id = CASE WHEN EXCLUDED.anchor_log_id > " + chainTable + ".anchor_log_id "
					+ "    THEN EXCLUDED.anchor_log_id ELSE " + chainTable + ".anchor_log_id END, "
					+ "anchor_hash = CASE WHEN EXCLUDED.anchor_log_id > " + chainTable + ".anchor_log_id "
					+ "    THEN EXCLUDED.anchor_hash ELSE " + chainTable + ".anchor_hash END, "
					+ "last_log_id = CASE WHEN EXCLUDED.last_log_id > " + chainTable + ".last_log_id "
					+ "    THEN EXCLUDED.last_log_id ELSE " + chainTable + ".last_log_id END, "
					+ "last_hash = CASE WHEN EXCLUDED.last_log_id > " + chainTable + ".last_log_id "
					+ "    THEN EXCLUDED.last_hash ELSE " + chainTable + ".last_hash END, "
					+ "update_time = CURRENT_TIMESTAMP",
				tenantKey, maxLogId, recordHash, maxLogId, recordHash));
		}

		@Override
		public void detachAndDropPartition(String parentTable, String partitionName) {
			String safeParent = validateTableName(parentTable);
			if (parsePartitionMonth(safeParent, partitionName) == null) {
				throw new IllegalArgumentException("非法分区表名：" + partitionName);
			}
			runInTx(() -> {
				Db.updateBySql("ALTER TABLE " + safeParent + " DETACH PARTITION \"" + partitionName + "\"");
				Db.updateBySql("DROP TABLE IF EXISTS \"" + partitionName + "\"");
			});
		}

		@Override
		public void dropOrphanPartition(String partitionName) {
			if (partitionName == null || !SAFE_TABLE_NAME.matcher(partitionName).matches()) {
				throw new IllegalArgumentException("非法孤儿分区名：" + partitionName);
			}
			runInTx(() -> Db.updateBySql("DROP TABLE IF EXISTS \"" + partitionName + "\""));
		}

		private void runInTx(Runnable action) {
			TenantContext.ignore(() -> {
				if (requiresNewTx == null) {
					action.run();
				} else {
					requiresNewTx.executeWithoutResult(status -> action.run());
				}
				return null;
			});
		}

		private static List<String> extractNames(List<Row> rows) {
			if (rows == null || rows.isEmpty()) {
				return List.of();
			}
			List<String> out = new ArrayList<>(rows.size());
			for (Row r : rows) {
				Object v = r.getIgnoreCase("name");
				if (v != null && !v.toString().isBlank()) {
					out.add(v.toString());
				}
			}
			return out;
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
	}
}
