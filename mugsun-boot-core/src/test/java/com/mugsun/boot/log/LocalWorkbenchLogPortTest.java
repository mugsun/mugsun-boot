package com.mugsun.boot.log;

import com.mugsun.boot.gen.DbDialects;
import com.mugsun.boot.gen.SqlDialect;
import com.mugsun.boot.log.entity.SysLoginLog;
import com.mugsun.boot.log.entity.SysOperLog;
import com.mugsun.boot.log.mapper.SysLoginLogMapper;
import com.mugsun.boot.log.mapper.SysOperLogMapper;
import com.mugsun.boot.tenant.TenantContext;
import com.mybatisflex.core.query.QueryWrapper;
import com.mybatisflex.core.row.Db;
import com.mybatisflex.core.row.Row;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link LocalWorkbenchLogPort} 单元测试：覆盖六方言聚合 SQL、7 日零填充合并、上次成功登录与个人最近操作。
 */
class LocalWorkbenchLogPortTest {

	private final SysLoginLogMapper loginLogMapper = mock(SysLoginLogMapper.class);
	private final SysOperLogMapper operLogMapper = mock(SysOperLogMapper.class);
	private final LocalWorkbenchLogPort port = new LocalWorkbenchLogPort(loginLogMapper, operLogMapper);

	@AfterEach
	void tearDown() {
		TenantContext.clear();
	}

	@Test
	void activitySqlUsesDialectTruncateDateAcrossAllFourFamilies() {
		assertThat(LocalWorkbenchLogPort.loginActivitySql(SqlDialect.POSTGRES, "sys_login_log", true))
			.isEqualTo("SELECT CAST(login_time AS DATE) AS \"d\", count(*) AS \"c\" "
				+ "FROM sys_login_log WHERE is_deleted = 0 AND tenant_id = ? AND login_time >= ? "
				+ "GROUP BY CAST(login_time AS DATE)");
		assertThat(LocalWorkbenchLogPort.loginActivitySql(SqlDialect.ORACLE, "mugsun.sys_login_log", false))
			.isEqualTo("SELECT TRUNC(login_time) AS \"d\", count(*) AS \"c\" "
				+ "FROM mugsun.sys_login_log WHERE is_deleted = 0 AND login_time >= ? "
				+ "GROUP BY TRUNC(login_time)");
		assertThat(LocalWorkbenchLogPort.operActivitySql(SqlDialect.MYSQL, "sys_oper_log", true))
			.isEqualTo("SELECT DATE(create_time) AS \"d\", count(*) AS \"c\" "
				+ "FROM sys_oper_log WHERE is_deleted = 0 AND tenant_id = ? AND create_time >= ? "
				+ "GROUP BY DATE(create_time)");
		assertThat(LocalWorkbenchLogPort.operActivitySql(SqlDialect.SQLSERVER, "sys_oper_log", false))
			.isEqualTo("SELECT CAST(create_time AS DATE) AS \"d\", count(*) AS \"c\" "
				+ "FROM sys_oper_log WHERE is_deleted = 0 AND create_time >= ? "
				+ "GROUP BY CAST(create_time AS DATE)");
	}

	@Test
	void mergeActivity7dZeroFillsSevenConsecutiveDaysAndHandlesOracleUppercaseBigDecimal() {
		LocalDate today = LocalDate.of(2026, 12, 27);
		Row loginRow1 = new Row();
		loginRow1.set("d", java.sql.Date.valueOf(LocalDate.of(2026, 12, 21)));
		loginRow1.set("c", 3L);
		Row loginRow2 = new Row();
		loginRow2.set("D", LocalDate.of(2026, 12, 27));
		loginRow2.set("C", BigDecimal.valueOf(5));

		Row operRow = new Row();
		operRow.set("D", java.sql.Timestamp.valueOf(LocalDateTime.of(2026, 12, 27, 0, 0, 0)));
		operRow.set("C", 12);

		List<Map<String, Object>> merged = LocalWorkbenchLogPort.mergeActivity7d(
			today, List.of(loginRow1, loginRow2), List.of(operRow));

		assertThat(merged).hasSize(7);
		assertThat(merged.stream().map(m -> m.get("date")).toList()).containsExactly(
			"2026-12-21", "2026-12-22", "2026-12-23", "2026-12-24", "2026-12-25", "2026-12-26", "2026-12-27");
		assertThat(merged.get(0)).containsEntry("loginCount", 3L).containsEntry("operCount", 0L);
		assertThat(merged.get(1)).containsEntry("loginCount", 0L).containsEntry("operCount", 0L);
		assertThat(merged.get(6)).containsEntry("loginCount", 5L).containsEntry("operCount", 12L);
	}

	@Test
	void windowStartAndZeroFillFollowRequestedNaturalDays() {
		LocalDate today = LocalDate.of(2026, 1, 4);
		try (MockedStatic<DbDialects> dialects = mockStatic(DbDialects.class);
			 MockedStatic<Db> db = mockStatic(Db.class)) {
			dialects.when(DbDialects::current).thenReturn(SqlDialect.POSTGRES);
			for (int days : List.of(14, 30, 7)) {
				LocalDate start = today.minusDays(days - 1L);
				Row row = new Row();
				row.set("d", start);
				row.set("c", 8L);
				db.when(() -> Db.selectListBySql(anyString(), org.mockito.ArgumentMatchers.eq("t1"),
					org.mockito.ArgumentMatchers.eq(start.atStartOfDay()))).thenReturn(List.of(row));
				var rows = port.activity("t1", days == 7 ? -1 : days, today);
				assertThat(rows).hasSize(days);
				assertThat(rows.getFirst()).containsEntry("date", start.toString())
					.containsEntry("loginCount", 8L).containsEntry("operCount", 8L);
				assertThat(rows.getLast()).containsEntry("date", today.toString()).containsEntry("operCount", 0L);
			}
		}
	}

	@Test
	void activity7dGracefullyDegradesWhenOneLogTableThrows() {
		LocalDate today = LocalDate.of(2026, 12, 27);
		Row operRow = new Row();
		operRow.set("d", "2026-12-27");
		operRow.set("c", 7L);

		try (MockedStatic<DbDialects> dialects = mockStatic(DbDialects.class);
			 MockedStatic<Db> db = mockStatic(Db.class)) {
			dialects.when(DbDialects::current).thenReturn(SqlDialect.POSTGRES);
			db.when(() -> Db.selectListBySql(anyString(), any(), any())).thenAnswer(inv -> {
				String sql = inv.getArgument(0);
				if (sql.contains("sys_login_log")) {
					throw new RuntimeException("db glitch");
				}
				return List.of(operRow);
			});

			List<Map<String, Object>> result = port.activity7d("100001", today);
			assertThat(result).hasSize(7);
			assertThat(result.get(6)).containsEntry("date", "2026-12-27")
				.containsEntry("loginCount", 0L)
				.containsEntry("operCount", 7L);
		}
	}

	@Test
	void myLastLoginPicksPreviousRowWhenTwoExistAndCurrentRowWhenOnlyOneExists() {
		SysLoginLog current = new SysLoginLog();
		current.setLoginTime(LocalDateTime.of(2026, 12, 27, 15, 56, 1));
		current.setIp("127.0.0.1");
		current.setLoginLocation("本地");
		current.setBrowser("Chrome");
		current.setOs("OSX");

		SysLoginLog previous = new SysLoginLog();
		previous.setLoginTime(LocalDateTime.of(2026, 12, 26, 9, 30, 0));
		previous.setIp("10.0.0.8");
		previous.setLoginLocation("上海");
		previous.setBrowser("Firefox");
		previous.setOs("Linux");

		String[] capturedTenant = new String[1];
		when(loginLogMapper.selectListByQuery(any(QueryWrapper.class))).thenAnswer(inv -> {
			capturedTenant[0] = TenantContext.current();
			return List.of(current, previous);
		});

		Map<String, Object> twoRows = port.myLastLogin("admin", "000000");
		assertThat(capturedTenant[0]).isEqualTo("000000");
		assertThat(twoRows).containsExactlyInAnyOrderEntriesOf(Map.of(
			"loginTime", "2026-12-26 09:30:00",
			"ip", "10.0.0.8",
			"loginLocation", "上海",
			"browser", "Firefox",
			"os", "Linux"
		));

		// 仅一条登录记录时回退取 index 0；loginTime 为空时回退 createTime
		SysLoginLog firstOnly = new SysLoginLog();
		firstOnly.setCreateTime(LocalDateTime.of(2026, 12, 27, 8, 0, 0));
		firstOnly.setIp("192.168.1.2");
		firstOnly.setBrowser("Edge");
		firstOnly.setOs("Windows");
		when(loginLogMapper.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(firstOnly));

		Map<String, Object> oneRow = port.myLastLogin("alice", "100001");
		assertThat(oneRow).containsEntry("loginTime", "2026-12-27 08:00:00")
			.containsEntry("ip", "192.168.1.2")
			.containsEntry("loginLocation", null)
			.containsEntry("browser", "Edge")
			.containsEntry("os", "Windows");

		// 无记录或空白用户名返回 null
		when(loginLogMapper.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of());
		assertThat(port.myLastLogin("ghost", "100001")).isNull();
		assertThat(port.myLastLogin("  ", "100001")).isNull();
	}

	@Test
	void myLastLoginWithNullUserTenantUsesIgnoreScopeWithTenantIsNullCondition() {
		String[] capturedRawTenant = new String[1];
		when(loginLogMapper.selectListByQuery(any(QueryWrapper.class))).thenAnswer(inv -> {
			capturedRawTenant[0] = TenantContext.getRaw();
			return List.of();
		});

		assertThat(port.myLastLogin("unassigned", null)).isNull();
		assertThat(capturedRawTenant[0]).isEqualTo(TenantContext.IGNORE);
		ArgumentCaptor<QueryWrapper> captor = ArgumentCaptor.forClass(QueryWrapper.class);
		verify(loginLogMapper).selectListByQuery(captor.capture());
		assertThat(captor.getValue().toSQL()).containsIgnoringCase("tenant_id IS NULL");
	}

	@Test
	void myRecentOpsMapsFieldsAndHonorsTenantScope() {
		SysOperLog op = new SysOperLog();
		op.setTitle("修改用户");
		op.setRequestMethod("PUT");
		op.setStatus(1);
		op.setDuration(42L);
		op.setCreateTime(LocalDateTime.of(2026, 12, 27, 16, 48, 50));

		String[] capturedTenant = new String[1];
		when(operLogMapper.selectListByQuery(any(QueryWrapper.class))).thenAnswer(inv -> {
			capturedTenant[0] = TenantContext.current();
			return List.of(op);
		});

		List<Map<String, Object>> ops = port.myRecentOps("117929839028000111", "100001", 6);
		assertThat(capturedTenant[0]).isEqualTo("100001");
		assertThat(ops).hasSize(1);
		assertThat(ops.get(0)).containsExactlyInAnyOrderEntriesOf(Map.of(
			"title", "修改用户",
			"requestMethod", "PUT",
			"status", 1,
			"duration", 42L,
			"createTime", "2026-12-27 16:48:50"
		));

		// 超管全平台视图（tenantId == null）走 ignore 作用域
		String[] capturedRaw = new String[1];
		when(operLogMapper.selectListByQuery(any(QueryWrapper.class))).thenAnswer(inv -> {
			capturedRaw[0] = TenantContext.getRaw();
			return List.of();
		});
		assertThat(port.myRecentOps("1", null, 6)).isEmpty();
		assertThat(capturedRaw[0]).isEqualTo(TenantContext.IGNORE);
	}

	@Test
	void myRecentOpsRejectsBlankOperatorOrNonPositiveLimit() {
		assertThat(port.myRecentOps("", "000000", 6)).isEmpty();
		assertThat(port.myRecentOps(null, "000000", 6)).isEmpty();
		assertThat(port.myRecentOps("1", "000000", 0)).isEmpty();
		verifyNoInteractions(operLogMapper);
	}
}
