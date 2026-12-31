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

/** 漏斗分析服务单测：步骤顺序/去重、时间窗与天数校验、租户隔离、SQL 链与零值兜底（零 Docker）。 */
class TrackFunnelServiceTest {

	private JdbcTemplate jdbc;
	private TrackTimezoneProperties timezones;
	private TrackFunnelService service;

	@SuppressWarnings("unchecked")
	@BeforeEach
	void setUp() {
		jdbc = mock(JdbcTemplate.class);
		timezones = new TrackTimezoneProperties();
		ObjectProvider<TrackFunnelService> self = mock(ObjectProvider.class);
		service = new TrackFunnelService(mock(DataSource.class), self, timezones);
		ReflectionTestUtils.setField(service, "jdbc", jdbc);
		when(self.getObject()).thenReturn(service);
		TenantContext.set("100001");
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
	void rejectsBlankOrOversizeOrMissingAppKey() {
		assertThatThrownBy(() -> service.funnel(null, "$pageview,buy", 7, 24L))
			.isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> service.funnel("   ", "$pageview,buy", 7, 24L))
			.isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> service.funnel("a".repeat(TrackConstants.APP_KEY_MAX_LEN + 1), "$pageview,buy", 7, 24L))
			.isInstanceOf(ServiceException.class);

		when(jdbc.queryForObject(anyString(), eq(Long.class), any())).thenReturn(0L);
		assertThatThrownBy(() -> service.funnel("ak_missing", "$pageview,buy", 7, 24L))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("应用不存在");
	}

	@Test
	void rejectsCrossTenantAppFailClosed() {
		when(jdbc.queryForObject(
			eq("SELECT count(*) FROM track_app WHERE app_key = ? AND is_deleted = 0"),
			eq(Long.class), eq("ak_other"))).thenReturn(1L);
		when(jdbc.queryForObject(
			contains("AND tenant_id = ?"),
			eq(Long.class), any(Object[].class))).thenReturn(0L);

		assertThatThrownBy(() -> service.funnel("ak_other", "$pageview,submit_order", 7, 24L))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("无权访问");
	}

	@Test
	void failsClosedWhenTenantContextIsMissing() {
		TenantContext.clear();
		when(jdbc.queryForObject(
			eq("SELECT count(*) FROM track_app WHERE app_key = ? AND is_deleted = 0"),
			eq(Long.class), eq("ak_demo"))).thenReturn(1L);

		assertThatThrownBy(() -> service.funnel("ak_demo", "$pageview,submit_order", 7, 24L))
			.isInstanceOf(TenantException.class);
	}

	@Test
	void rejectsEmptySingleDuplicateOrExcessiveSteps() {
		stubAppExistsAndVisible();
		assertThatThrownBy(() -> service.funnel("ak_demo", null, 7, 24L))
			.isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> service.funnel("ak_demo", " , , ", 7, 24L))
			.isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> service.funnel("ak_demo", "$pageview", 7, 24L))
			.isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> service.funnel("ak_demo", "buy, buy , buy", 7, 24L))
			.as("去重后不足 2 步必拒").isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> service.funnel("ak_demo", "s1,s2,s3,s4,s5,s6", 7, 24L))
			.as("超过 FUNNEL_STEPS_MAX=5 步必拒").isInstanceOf(ServiceException.class);
	}

	@Test
	void rejectsInvalidStepEventNamesIncludingFakeReservedAndSqlInjection() {
		stubAppExistsAndVisible();
		assertThatThrownBy(() -> service.funnel("ak_demo", "$pageview,$not_in_whitelist", 7, 24L))
			.isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> service.funnel("ak_demo", "$pageview,123_starts_with_digit", 7, 24L))
			.isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> service.funnel("ak_demo", "$pageview,buy;DROP TABLE track_event", 7, 24L))
			.isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> service.funnel("ak_demo", "$pageview,bad-hyphen", 7, 24L))
			.isInstanceOf(ServiceException.class);
	}

	@Test
	void validatesDaysBoundsAndDefaultsNullToSeven() {
		stubAppExistsAndVisible();
		assertThatThrownBy(() -> service.funnel("ak_demo", "$pageview,buy", 0, 24L))
			.isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> service.funnel("ak_demo", "$pageview,buy", -3, 24L))
			.isInstanceOf(ServiceException.class);
		assertThatThrownBy(() -> service.funnel("ak_demo", "$pageview,buy", TrackConstants.FUNNEL_DAYS_MAX + 1, 24L))
			.isInstanceOf(ServiceException.class);

		when(jdbc.queryForList(anyString(), any(Object[].class)))
			.thenReturn(List.of(Map.of("c1", 50L, "c2", 20L)));
		Map<String, Object> res = service.funnel("ak_demo", "$pageview,buy", null, null);
		assertThat(res.get("days")).isEqualTo(7);
		assertThat(res.get("windowHours")).isEqualTo(TrackConstants.FUNNEL_WINDOW_DEFAULT_HOURS);
	}

	@Test
	void validatesWindowHoursWhitelist() {
		stubAppExistsAndVisible();
		for (long invalid : List.of(-1L, 0L, 2L, 12L, 48L, 72L, 336L)) {
			assertThatThrownBy(() -> service.funnel("ak_demo", "$pageview,buy", 7, invalid))
				.as("windowHours=%d 应被白名单拒绝", invalid)
				.isInstanceOf(ServiceException.class);
		}
		when(jdbc.queryForList(anyString(), any(Object[].class)))
			.thenReturn(List.of(Map.of("c1", 10L, "c2", 5L)));
		for (long valid : List.of(1L, 24L, 168L)) {
			Map<String, Object> res = service.funnel("ak_demo", "$pageview,buy", 7, valid);
			assertThat(res.get("windowHours")).isEqualTo(valid);
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	void deduplicatesStepsPreservingOrderAndComputesStepCounts() {
		stubAppExistsAndVisible();
		when(jdbc.queryForList(anyString(), any(Object[].class)))
			.thenReturn(List.of(Map.of("c1", 100L, "c2", 45L, "c3", 12L)));

		Map<String, Object> res = service.funnel("ak_demo", " $pageview , add_cart , $pageview , checkout ", 14, 1L);

		assertThat(res.get("days")).isEqualTo(14);
		assertThat(res.get("windowHours")).isEqualTo(1L);
		assertThat(res.get("actor")).isEqualTo("merged");

		List<Map<String, Object>> steps = (List<Map<String, Object>>) res.get("steps");
		assertThat(steps).hasSize(3);
		assertThat(steps.get(0)).containsEntry("eventName", "$pageview").containsEntry("count", 100L);
		assertThat(steps.get(1)).containsEntry("eventName", "add_cart").containsEntry("count", 45L);
		assertThat(steps.get(2)).containsEntry("eventName", "checkout").containsEntry("count", 12L);

		// 核对 SQL 使用 (received_at, id) 接收序、时间窗参数与租户过滤
		ArgumentCaptor<String> sqlCap = ArgumentCaptor.forClass(String.class);
		ArgumentCaptor<Object[]> argsCap = ArgumentCaptor.forClass(Object[].class);
		verify(jdbc).queryForList(sqlCap.capture(), argsCap.capture());
		String sql = sqlCap.getValue();
		assertThat(sql)
			.contains("AND e.tenant_id = ?")
			.contains("s1 AS")
			.contains("s2 AS")
			.contains("s3 AS")
			.contains("make_interval(hours => ?)")
			.contains("ORDER BY received_at ASC, id ASC");
		assertThat(argsCap.getValue()).contains("ak_demo", "100001", "$pageview", "add_cart", "checkout", 1);
	}

	@Test
	@SuppressWarnings("unchecked")
	void handlesZeroCountsAndNullCountsWithoutZeroDivisionOrNpe() {
		Map<String, Object> row = new LinkedHashMap<>();
		row.put("c1", 0L);
		row.put("c2", null);
		when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(row));

		Map<String, Object> res = service.cachedFunnel("ak_demo", "$pageview,checkout", 7, 24L, "100001", "Asia/Shanghai");

		List<Map<String, Object>> steps = (List<Map<String, Object>>) res.get("steps");
		assertThat(steps).hasSize(2);
		assertThat(steps.get(0)).containsEntry("count", 0L);
		assertThat(steps.get(1)).containsEntry("count", 0L);
	}

	@Test
	void superAdminScopeOmitsTenantFilterInSql() {
		TenantContext.set(TenantContext.ALL);
		when(jdbc.queryForObject(
			eq("SELECT count(*) FROM track_app WHERE app_key = ? AND is_deleted = 0"),
			eq(Long.class), any())).thenReturn(1L);
		when(jdbc.queryForObject(
			eq("SELECT count(*) FROM track_app WHERE app_key = ? AND is_deleted = 0"),
			eq(Long.class), any(Object[].class))).thenReturn(1L);
		when(jdbc.queryForList(anyString(), any(Object[].class)))
			.thenReturn(List.of(Map.of("c1", 8L, "c2", 3L)));

		service.funnel("ak_demo", "$pageview,checkout", 7, 24L);

		ArgumentCaptor<String> sqlCap = ArgumentCaptor.forClass(String.class);
		var args = ArgumentCaptor.forClass(Object[].class);
		verify(jdbc).queryForList(sqlCap.capture(), args.capture());
		assertThat(sqlCap.getValue()).contains("m.tenant_id = e.tenant_id").doesNotContain("AND e.tenant_id = ?");
		assertThat(args.getValue()).hasSize(8).doesNotContain("100001", TenantContext.ALL, TenantContext.IGNORE);
	}

	@Test
	@SuppressWarnings("unchecked")
	void buildsFullFiveStepCteChainAtMaxStepsLimit() {
		when(jdbc.queryForList(anyString(), any(Object[].class)))
			.thenReturn(List.of(Map.of("c1", 1000, "c2", 600, "c3", 300, "c4", 150, "c5", 60)));

		Map<String, Object> res = service.cachedFunnel(
			"ak_demo", "s1,s2,s3,s4,s5", TrackConstants.FUNNEL_DAYS_MAX, 168L, "100001", "UTC");

		List<Map<String, Object>> steps = (List<Map<String, Object>>) res.get("steps");
		assertThat(steps).hasSize(5);
		assertThat(steps).extracting(m -> m.get("count")).containsExactly(1000L, 600L, 300L, 150L, 60L);

		ArgumentCaptor<String> sqlCap = ArgumentCaptor.forClass(String.class);
		verify(jdbc).queryForList(sqlCap.capture(), any(Object[].class));
		assertThat(sqlCap.getValue())
			.contains("s1 AS", "s2 AS", "s3 AS", "s4 AS", "s5 AS")
			.contains("AS \"c5\"");
	}

	@Test
	void trimsAppKeyAndResolvesTenantConfiguredTimezone() {
		timezones.setTenants(Map.of("100001", "America/New_York"));
		stubAppExistsAndVisible();
		when(jdbc.queryForList(anyString(), any(Object[].class)))
			.thenReturn(List.of(Map.of("c1", 5L, "c2", 2L)));

		Map<String, Object> res = service.funnel("  ak_demo  ", "$pageview,checkout", 1, 24L);
		assertThat(res.get("days")).isEqualTo(1);
		ArgumentCaptor<Object[]> argsCap = ArgumentCaptor.forClass(Object[].class);
		verify(jdbc).queryForList(anyString(), argsCap.capture());
		assertThat(argsCap.getValue()[0]).isEqualTo("ak_demo");
	}

	@Test
	@SuppressWarnings("unchecked")
	void acceptsPredefinedEventsAndPreservesMonotonicConversionCounts() {
		stubAppExistsAndVisible();
		when(jdbc.queryForList(anyString(), any(Object[].class)))
			.thenReturn(List.of(Map.of("c1", 250L, "c2", 125L, "c3", 25L)));

		Map<String, Object> res = service.funnel("ak_demo", "$session_start,$pageview,$click", 7, 24L);
		List<Map<String, Object>> steps = (List<Map<String, Object>>) res.get("steps");
		assertThat(steps).extracting(m -> m.get("eventName")).containsExactly("$session_start", "$pageview", "$click");
		long c1 = (long) steps.get(0).get("count");
		long c2 = (long) steps.get(1).get("count");
		long c3 = (long) steps.get(2).get("count");
		assertThat((double) c2 / c1).isEqualTo(0.5);
		assertThat((double) c3 / c1).isEqualTo(0.1);
	}
}
