package com.mugsun.boot.track;

import com.mugsun.boot.common.constant.TrackConstants;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.boot.tenant.TenantException;
import com.mugsun.core.tool.exception.ServiceException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 留存分析服务单测：cohort 日×D+N 矩阵组装、天数钳制、回看窗边界、租户与时区隔离（零 Docker）。 */
class TrackRetentionServiceTest {

	private JdbcTemplate jdbc;
	private TrackTimezoneProperties timezones;
	private TrackRetentionService service;

	@SuppressWarnings("unchecked")
	@BeforeEach
	void setUp() {
		jdbc = mock(JdbcTemplate.class);
		timezones = new TrackTimezoneProperties();
		ObjectProvider<TrackRetentionService> self = mock(ObjectProvider.class);
		service = new TrackRetentionService(mock(DataSource.class), self, timezones);
		ReflectionTestUtils.setField(service, "jdbc", jdbc);
		when(self.getObject()).thenReturn(service);
		TenantContext.set("200001");
	}

	@AfterEach
	void tearDown() {
		TenantContext.clear();
	}

	private void stubAppExistsAndVisible() {
		when(jdbc.queryForObject(
			eq("SELECT count(*) FROM track_app WHERE app_key = ? AND is_deleted = 0"),
			eq(Long.class), any())).thenReturn(1L);
		when(jdbc.queryForObject(
			contains("FROM track_app WHERE app_key = ? AND is_deleted = 0 AND tenant_id = ?"),
			eq(Long.class), any(Object[].class))).thenReturn(1L);
	}

	@Test
	void rejectsBlankOversizeOrMissingAppKey() {
		assertThatThrownBy(() -> service.retention(null, 7)).isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> service.retention("  ", 7)).isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> service.retention("x".repeat(TrackConstants.APP_KEY_MAX_LEN + 1), 7))
			.isInstanceOf(ServiceException.class);

		when(jdbc.queryForObject(anyString(), eq(Long.class), any())).thenReturn(0L);
		assertThatThrownBy(() -> service.retention("ak_none", 7))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("应用不存在");
	}

	@Test
	void rejectsCrossTenantAppAndMissingTenantContextFailClosed() {
		when(jdbc.queryForObject(
			eq("SELECT count(*) FROM track_app WHERE app_key = ? AND is_deleted = 0"),
			eq(Long.class), eq("ak_other"))).thenReturn(1L);
		when(jdbc.queryForObject(
			contains("AND tenant_id = ?"),
			eq(Long.class), any(Object[].class))).thenReturn(0L);

		assertThatThrownBy(() -> service.retention("ak_other", 7))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("无权访问");

		TenantContext.clear();
		assertThatThrownBy(() -> service.retention("ak_other", 7))
			.isInstanceOf(TenantException.class);
	}

	@Test
	void clampsDaysOutsideRangeAndSetsClampedFlagAccurately() {
		stubAppExistsAndVisible();
		when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of());

		Map<String, Object> defaultRes = service.retention("ak_demo", null);
		assertThat(defaultRes.get("days")).isEqualTo(7);
		assertThat(defaultRes.get("clamped")).isEqualTo(false);

		Map<String, Object> zeroRes = service.retention("ak_demo", 0);
		assertThat(zeroRes.get("days")).isEqualTo(7);
		assertThat(zeroRes.get("clamped")).isEqualTo(false);

		Map<String, Object> negRes = service.retention("ak_demo", -10);
		assertThat(negRes.get("days")).isEqualTo(7);
		assertThat(negRes.get("clamped")).isEqualTo(false);

		Map<String, Object> maxRes = service.retention("ak_demo", TrackConstants.RETENTION_DAYS_MAX);
		assertThat(maxRes.get("days")).isEqualTo(TrackConstants.RETENTION_DAYS_MAX);
		assertThat(maxRes.get("clamped")).isEqualTo(false);

		Map<String, Object> overRes = service.retention("ak_demo", TrackConstants.RETENTION_DAYS_MAX + 15);
		assertThat(overRes.get("days")).isEqualTo(TrackConstants.RETENTION_DAYS_MAX);
		assertThat(overRes.get("clamped")).isEqualTo(true);
	}

	@Test
	@SuppressWarnings("unchecked")
	void assemblesMultiCohortDayNRetentionMatrixPreservingDateAndOffsetOrder() {
		List<Map<String, Object>> grid = List.of(
			row("2026-12-20", 100L, 0, 100L),
			row("2026-12-20", 100L, 1, 42L),
			row("2026-12-20", 100L, 2, 25L),
			row("2026-12-21", 80L, 0, 80L),
			row("2026-12-21", 80L, 1, 32L),
			row("2026-12-22", 50L, 0, 50L)
		);
		when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(grid);

		Map<String, Object> res = service.cachedRetention("ak_demo", 3, "200001", "Asia/Shanghai");

		assertThat(res.get("days")).isEqualTo(3);
		assertThat(res.get("zone")).isEqualTo("Asia/Shanghai");
		assertThat(res.get("today")).isNotNull();

		List<Map<String, Object>> rows = (List<Map<String, Object>>) res.get("rows");
		assertThat(rows).hasSize(3);

		assertThat(rows.get(0)).containsEntry("cohortDate", "2026-12-20").containsEntry("cohortSize", 100L);
		assertThat((Map<String, Long>) rows.get(0).get("retained"))
			.containsExactly(Map.entry("0", 100L), Map.entry("1", 42L), Map.entry("2", 25L));

		assertThat(rows.get(1)).containsEntry("cohortDate", "2026-12-21").containsEntry("cohortSize", 80L);
		assertThat((Map<String, Long>) rows.get(1).get("retained"))
			.containsExactly(Map.entry("0", 80L), Map.entry("1", 32L));

		assertThat(rows.get(2)).containsEntry("cohortDate", "2026-12-22").containsEntry("cohortSize", 50L);
		assertThat((Map<String, Long>) rows.get(2).get("retained"))
			.containsExactly(Map.entry("0", 50L));
	}

	@Test
	@SuppressWarnings("unchecked")
	void handlesEmptyCohortGridGracefully() {
		when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of());

		Map<String, Object> res = service.cachedRetention("ak_demo", 7, "200001", "UTC");

		assertThat((List<?>) res.get("rows")).isEmpty();
		assertThat(res.get("days")).isEqualTo(7);
		assertThat(res.get("zone")).isEqualTo("UTC");
	}

	@Test
	@SuppressWarnings("unchecked")
	void handlesNullCountsInCohortGridWithoutNpe() {
		Map<String, Object> r = new LinkedHashMap<>();
		r.put("cohortDate", "2026-12-25");
		r.put("cohortSize", null);
		r.put("offset", 0);
		r.put("n", null);
		when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(r));

		Map<String, Object> res = service.cachedRetention("ak_demo", 1, "200001", "UTC");
		List<Map<String, Object>> rows = (List<Map<String, Object>>) res.get("rows");
		assertThat(rows).hasSize(1);
		assertThat(rows.get(0).get("cohortSize")).isEqualTo(0L);
		assertThat((Map<String, Long>) rows.get(0).get("retained")).containsEntry("0", 0L);
	}

	@Test
	void bindsCorrectLookbackWindowAndCohortBoundsInSqlArgs() {
		when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of());
		int days = 7;
		String zoneId = "Asia/Shanghai";

		Map<String, Object> res = service.cachedRetention("ak_demo", days, "200001", zoneId);
		LocalDate today = LocalDate.parse((String) res.get("today"));
		LocalDate expectedCohortStart = today.minusDays(days - 1L);
		LocalDate expectedLookbackStart = expectedCohortStart.minusDays(TrackConstants.RETENTION_LOOKBACK_DAYS);

		ArgumentCaptor<String> sqlCap = ArgumentCaptor.forClass(String.class);
		ArgumentCaptor<Object[]> argsCap = ArgumentCaptor.forClass(Object[].class);
		verify(jdbc).queryForList(sqlCap.capture(), argsCap.capture());

		String sql = sqlCap.getValue();
		Object[] args = argsCap.getValue();
		assertThat(sql)
			.contains("AT TIME ZONE ?")
			.contains("AND e.tenant_id = ?")
			.contains("WHERE first_day >= ? AND first_day <= ? AND first_day > ?");
		// 参数序：[zoneId, appKey, evFrom, now, tenant, cohortStart, todayLocal, lookbackStart, days-1]
		assertThat(args[0]).isEqualTo(zoneId);
		assertThat(args[1]).isEqualTo("ak_demo");
		assertThat(args[4]).isEqualTo("200001");
		assertThat(args[5]).isEqualTo(expectedCohortStart);
		assertThat(args[6]).isEqualTo(today);
		assertThat(args[7]).isEqualTo(expectedLookbackStart);
		assertThat(args[8]).isEqualTo(days - 1);
	}

	@Test
	void superAdminOmitsTenantClauseAndUsesTenantSpecificTimezone() {
		TenantContext.set(TenantContext.IGNORE);
		timezones.setDefaultZone("Europe/London");
		when(jdbc.queryForObject(
			eq("SELECT count(*) FROM track_app WHERE app_key = ? AND is_deleted = 0"),
			eq(Long.class), any())).thenReturn(1L);
		when(jdbc.queryForObject(
			eq("SELECT count(*) FROM track_app WHERE app_key = ? AND is_deleted = 0"),
			eq(Long.class), any(Object[].class))).thenReturn(1L);
		when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of());

		Map<String, Object> res = service.retention("ak_demo", 14);
		assertThat(res.get("zone")).isEqualTo(ZoneId.of("Europe/London").getId());
		assertThat(res.get("days")).isEqualTo(14);

		ArgumentCaptor<String> sqlCap = ArgumentCaptor.forClass(String.class);
		var args = ArgumentCaptor.forClass(Object[].class);
		verify(jdbc).queryForList(sqlCap.capture(), args.capture());
		assertThat(sqlCap.getValue()).contains("m.tenant_id = e.tenant_id").doesNotContain("AND e.tenant_id = ?");
		assertThat(args.getValue()).hasSize(8).doesNotContain("200001", TenantContext.ALL, TenantContext.IGNORE);
	}

	@Test
	@SuppressWarnings("unchecked")
	void preservesSparseDayOffsetsWhenIntermediateDaysHaveZeroRetention() {
		List<Map<String, Object>> sparse = List.of(
			row("2026-12-10", 40L, 0, 40L),
			row("2026-12-10", 40L, 3, 8L),
			row("2026-12-10", 40L, 7, 3L));
		when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(sparse);

		Map<String, Object> res = service.cachedRetention("ak_demo", 8, "200001", "Asia/Shanghai");
		List<Map<String, Object>> rows = (List<Map<String, Object>>) res.get("rows");
		assertThat(rows).hasSize(1);
		assertThat((Map<String, Long>) rows.get(0).get("retained"))
			.containsExactly(Map.entry("0", 40L), Map.entry("3", 8L), Map.entry("7", 3L));
	}

	@Test
	void trimsAppKeyAndAppliesTenantTimezoneOverride() {
		timezones.setTenants(Map.of("200001", "Asia/Tokyo"));
		stubAppExistsAndVisible();
		when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of());

		Map<String, Object> res = service.retention("  ak_demo  ", 1);
		assertThat(res.get("days")).isEqualTo(1);
		assertThat(res.get("zone")).isEqualTo("Asia/Tokyo");
		assertThat(res.get("clamped")).isEqualTo(false);
	}

	private static Map<String, Object> row(String cohortDate, long cohortSize, int offset, long n) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("cohortDate", cohortDate);
		m.put("cohortSize", cohortSize);
		m.put("offset", offset);
		m.put("n", n);
		return m;
	}
}
