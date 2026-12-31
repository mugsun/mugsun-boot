package com.mugsun.boot.track;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.boot.track.controller.TrackAnalysisController;
import com.mugsun.core.tool.exception.ServiceException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

import javax.sql.DataSource;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TrackUserSampleTest {
	private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
	private final LocalDate today = LocalDate.now(ZoneOffset.UTC);
	private final String cohort = today.minusDays(2).toString();
	private TrackFunnelService funnel;
	private TrackRetentionService retention;
	private TrackAnalysisController controller;

	@BeforeEach
	@SuppressWarnings("unchecked")
	void setUp() {
		var zones = new TrackTimezoneProperties();
		zones.setDefaultZone("UTC");
		var ds = mock(DataSource.class);
		funnel = new TrackFunnelService(ds, mock(ObjectProvider.class), zones);
		retention = new TrackRetentionService(ds, mock(ObjectProvider.class), zones);
		ReflectionTestUtils.setField(funnel, "jdbc", jdbc);
		ReflectionTestUtils.setField(retention, "jdbc", jdbc);
		controller = new TrackAnalysisController(null, funnel, retention, null, null);
		TenantContext.set("t1");
		when(jdbc.queryForObject(anyString(), eq(Long.class), any(Object[].class))).thenReturn(1L);
	}

	@AfterEach
	void clear() {
		TenantContext.clear();
	}

	@Test
	void existingPermissionsAndRequestDefaults() {
		assertRoute("funnelUsers", "/funnel/users", "sys:track-funnel:list", "7", "24", "0", "converted", "50");
		assertRoute("retentionUsers", "/retention/users", "sys:track-retention:list", "7", "1", "retained", "50");
	}

	private void assertRoute(String name, String path, String permission, String... defaults) {
		var method = Arrays.stream(TrackAnalysisController.class.getDeclaredMethods())
			.filter(m -> m.getName().equals(name)).findFirst().orElseThrow();
		assertThat(method.getAnnotation(GetMapping.class).value()).containsExactly(path);
		assertThat(method.getAnnotation(SaCheckPermission.class).value()).containsExactly(permission);
		assertThat(Arrays.stream(method.getParameters()).map(p -> p.getAnnotation(RequestParam.class).defaultValue())
			.filter(d -> !d.equals(org.springframework.web.bind.annotation.ValueConstants.DEFAULT_NONE)).toList())
			.containsExactly(defaults);
	}

	@Test
	void summariesAndSamplesJoinOnlyIdentitiesFromTheEventTenant() {
		when(jdbc.queryForList(anyString(), any(Object[].class)))
			.thenReturn(List.of(Map.of("c1", 1L, "c2", 1L)), List.of(), List.of(), List.of());
		funnel.cachedFunnel("k1", "v1,v2", 7, 24L, "t1", "UTC");
		funnel.users("k1", "v1,v2", 7, 24, 1, "converted", 50);
		retention.cachedRetention("k1", 7, "t1", "UTC");
		retention.users("k1", 7, cohort, 1, "retained", 50);

		var sql = ArgumentCaptor.forClass(String.class);
		var args = ArgumentCaptor.forClass(Object[].class);
		verify(jdbc, times(4)).queryForList(sql.capture(), args.capture());
		for (String query : sql.getAllValues()) {
			assertThat(query).contains("LEFT JOIN track_identity m ON m.app_key = e.app_key"
				+ " AND m.distinct_id = e.distinct_id AND m.tenant_id = e.tenant_id AND m.is_deleted = 0 WHERE")
				.containsOnlyOnce("AND e.tenant_id = ?");
		}
		args.getAllValues().forEach(values -> assertThat(values).containsOnlyOnce("t1"));
	}

	@Test
	void convertedUsesTargetAndDroppedExcludesItFromPreviousStep() {
		when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(
			List.of(Map.of("total", 101L, "distinctId", "v1", "userId", "1", "lastSessionId", "s1",
				"lastEventTime", 1L, "reachedStep", 1)),
			List.of(Map.of("total", 1L, "distinctId", "v2", "reachedStep", 0)));
		var yes = controller.funnelUsers("k1", "v1,v1,v2,v3", 7, 24, 1, "converted", 101).getData();
		var no = controller.funnelUsers("k1", "v1,v2,v3", 7, 24, 1, "dropped", 0).getData();
		assertThat(yes).containsEntry("stepIndex", 1).containsEntry("stepEvent", "v2")
			.containsEntry("totalMatched", 101L).containsEntry("limit", 100).containsEntry("truncated", true);
		assertThat(no).containsEntry("totalMatched", 1L).containsEntry("limit", 1).containsEntry("truncated", false);
		assertThat(first(yes)).containsEntry("distinctId", "v1").containsEntry("reachedStep", 1)
			.doesNotContainKey("total");
		assertThat(first(no)).containsEntry("distinctId", "v2").containsEntry("reachedStep", 0);
		var sql = ArgumentCaptor.forClass(String.class);
		var args = ArgumentCaptor.forClass(Object[].class);
		verify(jdbc, times(2)).queryForList(sql.capture(), args.capture());
		assertThat(sql.getAllValues().getFirst()).contains("FROM s2 a", "e.tenant_id = ?", "m.tenant_id = e.tenant_id",
			"make_interval(hours => ?)", "ORDER BY received_at ASC, id ASC", "LIMIT ?")
			.doesNotContain("NOT EXISTS", "s3 AS", "v1", "k1");
		assertThat(sql.getValue()).contains("FROM s1 a WHERE NOT EXISTS (SELECT 1 FROM s2 b WHERE b.actor = a.actor)");
		assertThat(args.getAllValues().getFirst()).endsWith("t1", "v1", "v2", "v1", "v2", 24, 100, 1);
		assertThat(args.getValue()).endsWith(24, 1, 0);
	}

	@Test
	void firstStepCannotDropAndUnauthorizedAppsNeverReadEvents() {
		var empty = funnel.users("k1", "v1,v2", 7, 1, 0, "dropped", 50);
		assertThat(empty).containsEntry("totalMatched", 0L).containsEntry("items", List.of());
		when(jdbc.queryForObject(contains("AND tenant_id = ?"), eq(Long.class), eq("k1"), eq("t2"))).thenReturn(0L);
		TenantContext.set("t2");
		invalid(() -> funnel.users("k1", "v1,v2", 7, 24, 1, "converted", 50));
		invalid(() -> funnel.users("k1", "v1,v2", 7, 24, 0, "dropped", 50));
		invalid(() -> retention.users("k1", 7, cohort, 1, "retained", 50));
		verify(jdbc, never()).queryForList(anyString(), any(Object[].class));
	}

	@Test
	void retentionPartitionsTheSameCohortByPresenceOnTargetDay() {
		Map<String, Object> returned = Map.of("total", 1L, "cohortSize", 2L, "distinctId", "v1",
			"firstTime", 1L, "returnTime", 2L, "lastSessionId", "s1", "retained", true);
		var lost = new LinkedHashMap<>(returned);
		lost.put("distinctId", "v2");
		lost.put("returnTime", null);
		lost.put("retained", false);
		when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(returned), List.of(lost));
		var yes = controller.retentionUsers("k1", 7, cohort, 1, "retained", 150).getData();
		var no = controller.retentionUsers("k1", 7, cohort, 1, "churned", -1).getData();
		assertThat(yes).containsEntry("cohortSize", 2L).containsEntry("limit", 100).containsEntry("totalMatched", 1L);
		assertThat(no).containsEntry("cohortSize", 2L).containsEntry("limit", 1).containsEntry("totalMatched", 1L);
		assertThat(first(yes)).containsEntry("retained", true).containsEntry("returnTime", 2L)
			.doesNotContainKeys("total", "cohortSize");
		assertThat(first(no)).containsEntry("retained", false).containsEntry("returnTime", null);
		assertThat(first(no).get("distinctId")).isNotEqualTo(first(yes).get("distinctId"));
		var sql = ArgumentCaptor.forClass(String.class);
		var args = ArgumentCaptor.forClass(Object[].class);
		verify(jdbc, times(2)).queryForList(sql.capture(), args.capture());
		assertThat(sql.getAllValues().getFirst()).isEqualTo(sql.getValue()).contains("AT TIME ZONE ?",
			"e.tenant_id = ?", "m.tenant_id = e.tenant_id", "min(day)", "a.return_at IS NOT NULL", "LIMIT ?");
		assertThat(args.getAllValues().getFirst()).startsWith("UTC", "k1").contains("t1", today.minusDays(36))
			.endsWith(today.minusDays(1), LocalDate.parse(cohort), true, true, 100);
		assertThat(args.getValue()).endsWith(true, false, 1);
	}

	@Test
	void zeroMatchesStillIncludesCohortAndFutureDaysCannotChurn() {
		when(jdbc.queryForList(anyString(), any(Object[].class)))
			.thenReturn(List.of(Map.of("cohortSize", 2L, "total", 0L)));
		var empty = retention.users("k1", 7, cohort, 7, "churned", 50);
		assertThat(empty).containsEntry("cohortSize", 2L).containsEntry("totalMatched", 0L)
			.containsEntry("items", List.of()).containsEntry("truncated", false);
		var args = ArgumentCaptor.forClass(Object[].class);
		verify(jdbc).queryForList(anyString(), args.capture());
		assertThat(args.getValue()).endsWith(false, false, 50);
	}

	@Test
	void deletedApplicationAndOtherTenantShareOneScopedVisibilityCheck() {
		String sql = "SELECT count(*) FROM track_app WHERE app_key = ? AND is_deleted = 0 AND tenant_id = ?";
		when(jdbc.queryForObject(eq(sql), eq(Long.class), eq("k1"), eq("t1"))).thenReturn(0L);
		when(jdbc.queryForObject(eq(sql), eq(Long.class), eq("k2"), eq("t1"))).thenReturn(0L);
		for (String key : List.of("k1", "k2")) {
			invalid(() -> funnel.users(key, "v1,v2", 7, 24, 0, "dropped", 50));
			invalid(() -> retention.users(key, 7, cohort, 1, "churned", 50));
			verify(jdbc, times(2)).queryForObject(sql, Long.class, key, "t1");
		}
		verifyNoMoreInteractions(jdbc);
	}

	@Test
	void limitsAreClampedEvenAtIntegerExtremesAndValuesStayBound() {
		String app = "k'1";
		for (int limit : List.of(Integer.MIN_VALUE, -1, 0, 1, 100, 101, Integer.MAX_VALUE)) {
			int expected = limit <= 1 ? 1 : 100;
			var f = funnel.users(app, "v1,v1,v2,v3,v4,v5", 30, 168, 4, "converted", limit);
			var r = retention.users(app, 30, cohort, 0, "retained", limit);
			assertThat(f).containsEntry("limit", expected).containsEntry("stepEvent", "v5");
			assertThat(r).containsEntry("limit", expected);
		}
		var sql = ArgumentCaptor.forClass(String.class);
		var args = ArgumentCaptor.forClass(Object[].class);
		verify(jdbc, times(14)).queryForList(sql.capture(), args.capture());
		int[] expected = {1, 1, 1, 1, 100, 100, 100};
		for (int i = 0; i < 14; i++) {
			String statement = sql.getAllValues().get(i);
			Object[] bindings = args.getAllValues().get(i);
			assertThat(statement).contains("e.app_key = ?", "e.tenant_id = ?", "LIMIT ?")
				.doesNotContain(app, cohort, "v1", "v5", "t1'");
			assertThat(statement.chars().filter(ch -> ch == '?').count()).isEqualTo(bindings.length);
			assertThat(bindings).contains(app, "t1");
			if (i % 2 == 0) {
				assertThat(statement).contains("FROM s5 a");
				assertThat(bindings).endsWith("v5", 168, expected[i / 2], 4);
			} else {
				assertThat(bindings).endsWith(LocalDate.parse(cohort), true, true, expected[i / 2]);
			}
		}
	}

	@Test
	void deduplicationAndStrictEnumsRejectInputsBeforeAnyLookup() {
		for (int index : List.of(-1, 2, Integer.MAX_VALUE)) {
			invalid(() -> funnel.users("k1", "v1, v2,v1", 7, 24, index, "converted", 50));
		}
		for (long hours : List.of(-1L, 0L, 2L, 23L, 25L, 169L, Long.MAX_VALUE)) {
			invalid(() -> funnel.users("k1", "v1,v2", 7, hours, 1, "converted", 50));
		}
		for (String value : List.of("v1'", "Converted", "retained ", "")) {
			invalid(() -> funnel.users("k1", "v1,v2", 7, 24, 1, value, 50));
			invalid(() -> retention.users("k1", 7, cohort, 1, value, 50));
		}
		for (String date : List.of("2026-02-30", "2026-13-01", "2026-01-01 ", "2026-01-01T00:00:00Z")) {
			invalid(() -> retention.users("k1", 7, date, 1, "retained", 50));
		}
		for (int offset : List.of(-1, 8, Integer.MAX_VALUE)) {
			invalid(() -> retention.users("k1", 7, cohort, offset, "churned", 50));
		}
		invalid(() -> funnel.users("k1", "v1,v2'", 7, 24, 1, "converted", 50));
		verifyNoInteractions(jdbc);
	}

	@Test
	void invalidInputsNeverReachTheEventTable() {
		invalid(() -> funnel.users("", "v1,v2", 7, 24, 0, "converted", 1));
		for (var steps : List.of("v1", "v1,v1", "v1,v?", "v1,v2,v3,v4,v5,v6")) {
			invalid(() -> funnel.users("k1", steps, 7, 24, 0, "converted", 1));
		}
		for (int d : List.of(0, 31)) {
			invalid(() -> funnel.users("k1", "v1,v2", d, 24, 0, "converted", 1));
			invalid(() -> retention.users("k1", d, cohort, 1, "retained", 1));
		}
		for (int k : List.of(-1, 2)) {
			invalid(() -> funnel.users("k1", "v1,v2", 7, 24, k, "converted", 1));
			invalid(() -> retention.users("k1", 1, cohort, k, "retained", 1));
		}
		invalid(() -> funnel.users("k1", "v1,v2", 7, 2, 1, "converted", 1));
		invalid(() -> funnel.users("k1", "v1,v2", 7, 1, 1, "v1", 1));
		invalid(() -> retention.users("", 7, cohort, 0, "retained", 1));
		invalid(() -> retention.users("k1", 7, cohort, 1, "v1", 1));
		for (var date : List.of("", "2026-02-29", "2026-1-1", "+02026-01-01", "v1")) {
			invalid(() -> retention.users("k1", 7, date, 1, "retained", 1));
		}
		verify(jdbc, never()).queryForList(anyString(), any(Object[].class));
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> first(Map<String, Object> result) {
		return ((List<Map<String, Object>>) result.get("items")).getFirst();
	}

	private static void invalid(Runnable action) {
		assertThatThrownBy(action::run).isInstanceOf(ServiceException.class);
	}
}
