package com.mugsun.boot.monitor;

import com.mugsun.boot.common.constant.MonitorConstants;
import com.mugsun.boot.system.service.ParamService;
import com.mugsun.core.lock.template.LockHandle;
import com.mugsun.core.lock.template.LockTemplate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PostgreSQL 日志表按月分区运维引擎 TDD 单测：
 * 覆盖表名/分区名白名单防 SQL 注入、月度预建窗口、保留期边界裁切、
 * {@code sys_oper_log} 删分区前每租户哈希锚点 fail-closed 保护、非 PG/普通表自动降级与调度任务锁保护。
 */
class LogPartitionManagerTest {

	@ParameterizedTest
	@ValueSource(strings = {
		"", "sys_user", "sys_api_log; DROP TABLE sys_user", "SYS_API_LOG",
		"sys_api_log' OR '1'='1", "../sys_api_log", "public.sys_api_log"
	})
	@DisplayName("表名白名单校验拦截一切非受管表与 SQL 注入负载")
	void rejectsInvalidOrInjectedTableNames(String badTable) {
		assertThatThrownBy(() -> LogPartitionManager.validateTableName(badTable))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"sys_oper_log_default",
		"sys_oper_log_2025_00",
		"sys_oper_log_2025_13",
		"sys_oper_log_1999_12",
		"sys_oper_log_2200_01",
		"sys_oper_log_2025_01; DROP TABLE sys_user--",
		"sys_oper_log_2025_01\"",
		"sys_api_log_2025_01",
		"sys_oper_log_202501",
		"sys_oper_log_2025_1"
	})
	@DisplayName("分区名解析校验拦截默认分区、越界年月、错表前缀与 SQL 注入负载")
	void parsePartitionMonthRejectsUnsafeOrNonMonthlyNames(String badPart) {
		assertThat(LogPartitionManager.parsePartitionMonth("sys_oper_log", badPart)).isNull();
	}

	@Test
	@DisplayName("分区名构造与解析支持合法年月边界（2000-01 / 2199-12）并严格校验 schema 前缀与成对引号")
	void buildsAndParsesValidMonthlyPartitionNames() {
		assertThat(LogPartitionManager.buildPartitionName("sys_oper_log", YearMonth.of(2000, 1)))
			.isEqualTo("sys_oper_log_2000_01");
		assertThat(LogPartitionManager.buildPartitionName("sys_oper_log", YearMonth.of(2199, 12)))
			.isEqualTo("sys_oper_log_2199_12");
		assertThat(LogPartitionManager.parsePartitionMonth("sys_oper_log", "sys_oper_log_2000_01"))
			.isEqualTo(YearMonth.of(2000, 1));
		assertThat(LogPartitionManager.parsePartitionMonth("sys_oper_log", "sys_oper_log_2199_12"))
			.isEqualTo(YearMonth.of(2199, 12));
		assertThat(LogPartitionManager.parsePartitionMonth("sys_oper_log", "public.\"sys_oper_log_2026_01\""))
			.isEqualTo(YearMonth.of(2026, 1));
		assertThat(LogPartitionManager.parsePartitionMonth("sys_oper_log", "a.b.sys_oper_log_2026_01")).isNull();
		assertThat(LogPartitionManager.parsePartitionMonth("sys_oper_log", "bad-schema.sys_oper_log_2026_01")).isNull();
		assertThat(LogPartitionManager.parsePartitionMonth("sys_oper_log", "\"\"")).isNull();
		assertThat(LogPartitionManager.parsePartitionMonth("sys_user", "sys_user_2026_01")).isNull();
		assertThat(LogPartitionManager.parsePartitionMonth(null, "sys_oper_log_2026_01")).isNull();
		assertThat(LogPartitionManager.parsePartitionMonth("sys_oper_log", null)).isNull();

		assertThatThrownBy(() -> LogPartitionManager.buildPartitionName("sys_oper_log", null))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> LogPartitionManager.buildPartitionName("sys_oper_log", YearMonth.of(1999, 12)))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> LogPartitionManager.buildPartitionName("sys_oper_log", YearMonth.of(2200, 1)))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	@DisplayName("月度窗口计算覆盖跨年预建 3 个月且正确钳位边界 [1, 12]")
	void calculatesUpcomingMonthsWindowAcrossYearBoundary() {
		assertThat(LogPartitionManager.upcomingMonths(YearMonth.of(2026, 11), 3))
			.containsExactly(
				YearMonth.of(2026, 11),
				YearMonth.of(2026, 12),
				YearMonth.of(2027, 1),
				YearMonth.of(2027, 2));
		assertThat(LogPartitionManager.upcomingMonths(YearMonth.of(2026, 1), 0))
			.containsExactly(YearMonth.of(2026, 1), YearMonth.of(2026, 2));
		assertThat(LogPartitionManager.upcomingMonths(YearMonth.of(2026, 1), 99))
			.hasSize(13);
		assertThatThrownBy(() -> LogPartitionManager.upcomingMonths(null, 3))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	@DisplayName("保留期边界裁切：仅当月分区上界（次月 1 日）<= 截止日期才允许整月 DROP")
	void evaluatesExpiredMonthBoundaryAccurately() {
		LocalDate midMarch = LocalDate.of(2026, 3, 16);
		assertThat(LogPartitionManager.isExpiredMonth(YearMonth.of(2026, 1), midMarch)).isTrue();
		assertThat(LogPartitionManager.isExpiredMonth(YearMonth.of(2026, 2), midMarch)).isTrue();
		assertThat(LogPartitionManager.isExpiredMonth(YearMonth.of(2026, 3), midMarch)).isFalse();
		assertThat(LogPartitionManager.isExpiredMonth(YearMonth.of(2026, 4), midMarch)).isFalse();

		// 精确落在次月 1 日：2026_02 上界为 2026-03-01（开区间不含 3 月 1 日），整体早于 3 月 1 日可安全删
		LocalDate marchFirst = LocalDate.of(2026, 3, 1);
		assertThat(LogPartitionManager.isExpiredMonth(YearMonth.of(2026, 2), marchFirst)).isTrue();
		assertThat(LogPartitionManager.isExpiredMonth(YearMonth.of(2026, 3), marchFirst)).isFalse();
		assertThat(LogPartitionManager.isExpiredMonth(null, marchFirst)).isFalse();
		assertThat(LogPartitionManager.isExpiredMonth(YearMonth.of(2026, 2), null)).isFalse();
	}

	@Test
	@DisplayName("自动探测 PG 分区表：仅对 relkind='p' 预建未来 3 个月分区，普通表与非 PG 零侵入跳过")
	void prebuildsOnlyForPostgresPartitionedTablesAndSkipsRegularOrNonPg() {
		LogPartitionProperties props = new LogPartitionProperties();
		props.setEnabled(true);
		props.setPrebuildMonths(3);

		StubPartitionDbOps ops = new StubPartitionDbOps();
		ops.postgres = true;
		ops.relkinds.put("sys_api_log", "p");
		ops.relkinds.put("sys_login_log", "p");
		ops.relkinds.put("sys_oper_log", "r"); // 普通非分区表
		ops.existingTables.add("sys_api_log_2026_05"); // 已存在的跳过

		LogPartitionManager mgr = new LogPartitionManager(props, null, ops);
		assertThat(mgr.isPartitionedTable("sys_api_log")).isTrue();
		assertThat(mgr.isPartitionedTable("sys_oper_log")).isFalse();
		assertThat(mgr.isPartitionedTable("unknown_table")).isFalse();

		Map<String, Integer> created = mgr.prebuildUpcomingPartitions(YearMonth.of(2026, 5));
		assertThat(created)
			.containsEntry("sys_api_log", 3)   // 05 已存在，新建 06/07/08
			.containsEntry("sys_login_log", 4) // 新建 05/06/07/08
			.doesNotContainKey("sys_oper_log");
		assertThat(ops.createdPartitions).containsExactly(
			"sys_api_log_2026_06[create_time:2026-06-01..2026-07-01)",
			"sys_api_log_2026_07[create_time:2026-07-01..2026-08-01)",
			"sys_api_log_2026_08[create_time:2026-08-01..2026-09-01)",
			"sys_login_log_2026_05[login_time:2026-05-01..2026-06-01)",
			"sys_login_log_2026_06[login_time:2026-06-01..2026-07-01)",
			"sys_login_log_2026_07[login_time:2026-07-01..2026-08-01)",
			"sys_login_log_2026_08[login_time:2026-08-01..2026-09-01)");

		// 非 PG 数据库（MySQL/DM8/openGauss/Oracle/SQLServer）零 DDL
		ops.postgres = false;
		assertThat(mgr.isPartitionedTable("sys_api_log")).isFalse();
		assertThat(mgr.prebuildUpcomingPartitions(YearMonth.of(2026, 5))).isEmpty();

		// 开关关闭时零 DDL
		ops.postgres = true;
		props.setEnabled(false);
		assertThat(mgr.isPartitionedTable("sys_api_log")).isFalse();
		assertThat(mgr.prebuildUpcomingPartitions(YearMonth.of(2026, 5))).isEmpty();
	}

	@Test
	@DisplayName("sys_oper_log 删过期月分区前强制按月升序持久化每租户最新锚点，异常则 fail-closed 严禁删表")
	void preservesPerTenantOperAnchorsBeforeDroppingAndFailsClosedOnBadAnchor() {
		LogPartitionProperties props = new LogPartitionProperties();
		ParamService paramService = mock(ParamService.class);
		StubPartitionDbOps ops = new StubPartitionDbOps();
		ops.postgres = true;
		ops.relkinds.put("sys_oper_log", "p");
		// 故意乱序提供，校验管理器按年月升序处理，并保留未到期月与 default 分区
		ops.children.put("sys_oper_log", List.of(
			"sys_oper_log_2026_02",
			"sys_oper_log_2026_01",
			"sys_oper_log_2026_03",
			"sys_oper_log_default",
			"sys_oper_log_2026_01; DROP TABLE sys_user"));
		ops.orphans.put("sys_oper_log", List.of("sys_oper_log_2025_12"));
		ops.rowEstimates.put("sys_oper_log_2026_01", 120_000L);
		ops.rowEstimates.put("sys_oper_log_2026_02", 80_000L);
		ops.rowEstimates.put("sys_oper_log_2025_12", 50_000L);
		ops.operAnchors.put("sys_oper_log_2026_01", List.of(
			new LogPartitionManager.TenantPartitionAnchor("000000", 1001L, "h-1001"),
			new LogPartitionManager.TenantPartitionAnchor("100001", 1005L, "h-1005")));
		ops.operAnchors.put("sys_oper_log_2026_02", List.of(
			new LogPartitionManager.TenantPartitionAnchor("000000", 2002L, "h-2002")));
		ops.operAnchors.put("sys_oper_log_2025_12", List.of(
			new LogPartitionManager.TenantPartitionAnchor("000000", 500L, "h-500")));

		LogPartitionManager mgr = new LogPartitionManager(props, paramService, ops);
		LogPartitionManager.DropResult res = mgr.dropExpiredPartitions(
			"sys_oper_log", LocalDateTime.of(2026, 3, 15, 0, 0));

		assertThat(res.partitioned()).isTrue();
		assertThat(res.droppedPartitions()).isEqualTo(3);
		assertThat(res.estimatedRowsDropped()).isEqualTo(250_000L);
		assertThat(res.droppedNames()).containsExactly(
			"sys_oper_log_2026_01", "sys_oper_log_2026_02", "sys_oper_log_2025_12");
		// 严格顺序：每张分区先持久化每租户锚点，再 DETACH+DROP
		assertThat(ops.events).containsExactly(
			"anchor:000000:1001:h-1001",
			"anchor:100001:1005:h-1005",
			"drop:sys_oper_log:sys_oper_log_2026_01",
			"anchor:000000:2002:h-2002",
			"drop:sys_oper_log:sys_oper_log_2026_02",
			"anchor:000000:500:h-500",
			"dropOrphan:sys_oper_log_2025_12");
		verify(paramService).setValue(MonitorConstants.PARAM_CHAIN_ANCHOR, "2002:h-2002");

		// fail-closed：空分区（无锚点行）安全跳过锚点写入；出现无效 id<=0 或空哈希则拒绝删表
		StubPartitionDbOps emptyOperOps = new StubPartitionDbOps();
		emptyOperOps.postgres = true;
		emptyOperOps.relkinds.put("sys_oper_log", "p");
		emptyOperOps.children.put("sys_oper_log", List.of("sys_oper_log_2025_10"));
		LogPartitionManager emptyOperMgr = new LogPartitionManager(props, paramService, emptyOperOps);
		LogPartitionManager.DropResult emptyRes = emptyOperMgr.dropExpiredPartitions(
			"sys_oper_log", LocalDateTime.of(2026, 3, 15, 0, 0));
		assertThat(emptyRes.droppedPartitions()).isEqualTo(1);
		assertThat(emptyOperOps.events).containsExactly("drop:sys_oper_log:sys_oper_log_2025_10");

		StubPartitionDbOps badOps = new StubPartitionDbOps();
		badOps.postgres = true;
		badOps.relkinds.put("sys_oper_log", "p");
		badOps.children.put("sys_oper_log", List.of("sys_oper_log_2025_11"));
		badOps.operAnchors.put("sys_oper_log_2025_11", List.of(
			new LogPartitionManager.TenantPartitionAnchor("000000", 0L, "h-zero")));
		LogPartitionManager badMgr = new LogPartitionManager(props, paramService, badOps);
		assertThatThrownBy(() -> badMgr.dropExpiredPartitions("sys_oper_log", LocalDateTime.of(2026, 3, 15, 0, 0)))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("拒绝删表以防断链");
		assertThat(badOps.events).isEmpty();
	}

	@Test
	@DisplayName("LocalLogCleanPort 协同：分区表走毫秒级 DROP PARTITION 零逐行删，普通表无缝回退分批 DELETE")
	void localLogCleanPortUsesPartitionDropForPartitionedAndBatchDeleteForRegular() {
		ParamService paramService = mock(ParamService.class);
		LogPartitionProperties props = new LogPartitionProperties();
		StubPartitionDbOps partOps = new StubPartitionDbOps();
		partOps.postgres = true;
		partOps.relkinds.put("sys_api_log", "p");    // 分区表
		partOps.relkinds.put("sys_error_log", "r");  // 普通表
		partOps.children.put("sys_api_log", List.of("sys_api_log_2024_01"));
		partOps.rowEstimates.put("sys_api_log_2024_01", 42_000L);
		LogPartitionManager mgr = new LogPartitionManager(props, paramService, partOps);

		Map<String, List<Long>> rows = new HashMap<>();
		rows.put("sys_error_log", new ArrayList<>(List.of(10L, 11L)));
		AtomicBoolean apiBatchDeleteCalled = new AtomicBoolean(false);
		LocalLogCleanPort.BatchDbOps batchOps = new LocalLogCleanPort.BatchDbOps() {
			@Override
			public LocalLogCleanPort.OperAnchor findOperAnchor(LocalDateTime operDeadline) {
				return null;
			}

			@Override
			public LocalLogCleanPort.OperAnchor findOperAnchorUpTo(LocalDateTime operDeadline, long maxId) {
				return null;
			}

			@Override
			public List<Long> selectExpiredIds(String table, String timeColumn, LocalDateTime deadline,
											   Long maxIdInclusive, int limit) {
				if ("sys_api_log".equals(table)) {
					apiBatchDeleteCalled.set(true);
				}
				return List.copyOf(rows.getOrDefault(table, List.of()));
			}

			@Override
			public int deleteByIdsInNewTx(String table, List<Long> ids) {
				rows.getOrDefault(table, new ArrayList<>()).removeAll(ids);
				return ids.size();
			}
		};

		LocalLogCleanPort port = new LocalLogCleanPort(paramService, batchOps, mgr, 2000, 500, 0L);
		Map<String, Integer> result = port.cleanExpired(30, 180);

		assertThat(apiBatchDeleteCalled).as("PG 分区表不得回退逐行 DELETE").isFalse();
		assertThat(result.get("apiLog")).isEqualTo(42_000);
		assertThat(result.get("errorLog")).isEqualTo(2);
		assertThat(partOps.events).containsExactly("drop:sys_api_log:sys_api_log_2024_01");
	}

	@Test
	@DisplayName("LogPartitionMaintenanceJob：分布式锁保护、同月节流与启动异常隔离")
	void maintenanceJobRespectsLockThrottleAndStartupResilience() {
		LogPartitionProperties props = new LogPartitionProperties();
		LogPartitionManager mgr = mock(LogPartitionManager.class);
		LockTemplate lockTemplate = mock(LockTemplate.class);
		LockHandle handle = mock(LockHandle.class);

		when(lockTemplate.tryLock(MonitorConstants.PARTITION_LOCK_NAME)).thenReturn(Optional.of(handle));
		when(mgr.prebuildUpcomingPartitions(YearMonth.now())).thenReturn(Map.of("sys_api_log", 3));

		LogPartitionMaintenanceJob job = new LogPartitionMaintenanceJob(props, mgr, lockTemplate);
		job.onApplicationReady();
		// 同月内 scheduledMaintain 节流跳过
		job.scheduledMaintain();
		verify(mgr).prebuildUpcomingPartitions(YearMonth.now());
		// maintainNow 绕过节流并返回新建分区汇总
		assertThat(job.maintainNow()).containsEntry("sys_api_log", 3);

		// 拿不到锁时安全跳过
		when(lockTemplate.tryLock(MonitorConstants.PARTITION_LOCK_NAME)).thenReturn(Optional.empty());
		assertThat(job.maintainNow()).isEmpty();

		// 启动期发生异常仅记录告警，绝不抛出打断启动
		when(lockTemplate.tryLock(MonitorConstants.PARTITION_LOCK_NAME)).thenThrow(new RuntimeException("redis down"));
		job.onApplicationReady();

		// 关闭开关时直接跳过，不抢锁
		props.setEnabled(false);
		LockTemplate lock2 = mock(LockTemplate.class);
		LogPartitionMaintenanceJob disabledJob = new LogPartitionMaintenanceJob(props, mgr, lock2);
		disabledJob.onApplicationReady();
		disabledJob.scheduledMaintain();
		assertThat(disabledJob.maintainNow()).isEmpty();
		verify(lock2, never()).tryLock(MonitorConstants.PARTITION_LOCK_NAME);
	}

	@Test
	@DisplayName("标准 DBA 脚本 scripts/pg-enable-log-partitions.sql 齐全并覆盖 5 张高频日志表")
	void dbaPartitionScriptCoversAllFivePrimaryLogTables() throws Exception {
		Path script = Path.of("../scripts/pg-enable-log-partitions.sql").normalize();
		assertThat(script).isRegularFile();
		String sql = Files.readString(script, StandardCharsets.UTF_8);
		for (String table : List.of("sys_api_log", "sys_error_log", "sys_oper_log", "sys_login_log", "sys_usual_log")) {
			assertThat(sql).contains(table).contains("PARTITION BY RANGE");
		}
		assertThat(sql).contains("idx_oper_log_tenant_chain_id").contains("uk_oper_log_chain_prev");
	}

	private static final class StubPartitionDbOps implements LogPartitionManager.PartitionDbOps {
		boolean postgres = true;
		final Map<String, String> relkinds = new LinkedHashMap<>();
		final Set<String> existingTables = new HashSet<>();
		final List<String> createdPartitions = new ArrayList<>();
		final Map<String, List<String>> children = new HashMap<>();
		final Map<String, List<String>> orphans = new HashMap<>();
		final Map<String, Long> rowEstimates = new HashMap<>();
		final Map<String, List<LogPartitionManager.TenantPartitionAnchor>> operAnchors = new HashMap<>();
		final List<String> events = new ArrayList<>();

		@Override
		public boolean isPostgreSql() {
			return postgres;
		}

		@Override
		public String findRelkind(String table) {
			return relkinds.get(table);
		}

		@Override
		public boolean tableExists(String tableName) {
			return existingTables.contains(tableName);
		}

		@Override
		public void createMonthPartition(String parentTable, String timeColumn, String partitionName,
										 LocalDate startInclusive, LocalDate endExclusive) {
			existingTables.add(partitionName);
			createdPartitions.add(partitionName + "[" + timeColumn + ":" + startInclusive + ".." + endExclusive + ")");
		}

		@Override
		public List<String> listChildPartitions(String parentTable) {
			return children.getOrDefault(parentTable, List.of());
		}

		@Override
		public List<String> listOrphanPartitionTables(String parentTable) {
			return orphans.getOrDefault(parentTable, List.of());
		}

		@Override
		public long estimateTableRows(String partitionName) {
			return rowEstimates.getOrDefault(partitionName, 0L);
		}

		@Override
		public List<LogPartitionManager.TenantPartitionAnchor> findLatestOperAnchorsInPartition(String partitionName) {
			return operAnchors.getOrDefault(partitionName, List.of());
		}

		@Override
		public void persistTenantAnchor(String tenantKey, long maxLogId, String recordHash) {
			events.add("anchor:" + tenantKey + ":" + maxLogId + ":" + recordHash);
		}

		@Override
		public void detachAndDropPartition(String parentTable, String partitionName) {
			events.add("drop:" + parentTable + ":" + partitionName);
		}

		@Override
		public void dropOrphanPartition(String partitionName) {
			events.add("dropOrphan:" + partitionName);
		}
	}
}
