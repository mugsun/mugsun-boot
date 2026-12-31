package com.mugsun.boot.monitor;

import cn.dev33.satoken.annotation.SaCheckPermission;
import cn.dev33.satoken.annotation.SaMode;
import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.monitor.controller.TraceLogController;
import com.mugsun.boot.monitor.entity.SysApiLog;
import com.mugsun.boot.monitor.entity.SysErrorLog;
import com.mugsun.boot.monitor.mapper.SysApiLogMapper;
import com.mugsun.boot.monitor.mapper.SysErrorLogMapper;
import com.mugsun.boot.support.TestJson;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.boot.tenant.TenantPackageModules;
import com.mugsun.boot.tenant.TenantValidator;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.dialect.DbType;
import com.mybatisflex.core.dialect.DialectFactory;
import com.mybatisflex.core.query.QueryWrapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class TraceLogServiceTest {

	private final SysApiLogMapper api = mock(SysApiLogMapper.class);
	private final SysErrorLogMapper error = mock(SysErrorLogMapper.class);
	private final TenantValidator tenants = mock(TenantValidator.class);
	private final TraceLogService service = new TraceLogService(api, error, tenants);
	private final TraceLogController controller = new TraceLogController(service);

	private MockedStatic<StpUtil> auth;

	@BeforeEach
	void grantBoth() {
		auth = mockStatic(StpUtil.class);
		auth.when(() -> StpUtil.hasPermission("sys:api-log:list")).thenReturn(true);
		auth.when(() -> StpUtil.hasPermission("sys:error-log:list")).thenReturn(true);
	}

	@AfterEach
	void closeAuth() {
		auth.close();
	}

	@Test
	void noPermissionNeverTouchesEitherSourceEvenIfCalledDirectly() {
		auth.reset();
		var result = TenantContext.execute("t1", () -> service.timeline("v1"));
		assertThat(result.total()).isZero();
		assertThat(result.allowedSources()).isEmpty();
		assertThat(result.events()).isEmpty();
		verifyNoInteractions(tenants, api, error);
	}

	@Test
	void apiOnlyNeverReadsErrors() {
		auth.when(() -> StpUtil.hasPermission("sys:error-log:list")).thenReturn(false);
		when(api.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(apiRow(1)));
		var result = TenantContext.execute("t1", () -> service.timeline("v1"));
		assertThat(result.allowedSources()).containsExactly("api");
		assertThat(result.counts()).isEqualTo(new TraceLogService.Counts(0, 1, 0, 0, 0));
		assertThat(result.total()).isEqualTo(1);
		verify(tenants, never()).validateForPath("t1", "/system/error-log/page");
		verifyNoInteractions(error);
	}

	@Test
	void errorOnlyScopesSameTraceToEachCurrentTenant() {
		auth.when(() -> StpUtil.hasPermission("sys:api-log:list")).thenReturn(false);
		var row = new SysErrorLog();
		row.setId(1L);
		when(error.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(row), List.of());
		var first = TenantContext.execute("t1", () -> service.timeline("v1"));
		var second = TenantContext.execute("t2", () -> service.timeline("v1"));
		assertThat(first.allowedSources()).containsExactly("error");
		assertThat(first.counts()).isEqualTo(new TraceLogService.Counts(0, 0, 1, 0, 0));
		assertThat(second.total()).isZero();
		var queries = ArgumentCaptor.forClass(QueryWrapper.class);
		verify(error, times(2)).selectListByQuery(queries.capture());
		assertThat(queries.getAllValues().getFirst().from("logs").toSQL()).contains("'t1'").doesNotContain("'t2'");
		assertThat(queries.getAllValues().getLast().from("logs").toSQL()).contains("'t2'").doesNotContain("'t1'");
		verify(tenants, never()).validateForPath("t1", "/system/api-log/page");
		verify(tenants, never()).validateForPath("t2", "/system/api-log/page");
		verifyNoInteractions(api);
	}

	@Test
	void permissionsAndPackageMustOverlapForTheSameSource() {
		when(tenants.validateForPath("t1", "/system/api-log/page")).thenReturn("v1");
		auth.when(() -> StpUtil.hasPermission("sys:error-log:list")).thenReturn(false);
		var denied = TenantContext.execute("t1", () -> controller.trace("v1").getData());
		assertThat(denied.allowedSources()).isEmpty();
		assertThat(denied.counts()).isEqualTo(new TraceLogService.Counts(0, 0, 0, 0, 0));
		assertThat(denied.events()).isEmpty();
		verifyNoInteractions(api, error);

		auth.when(() -> StpUtil.hasPermission("sys:error-log:list")).thenReturn(true);
		var visible = TenantContext.execute("t1", () -> controller.trace("v1").getData());
		assertThat(visible.allowedSources()).containsExactly("error");
		verify(error).selectListByQuery(any(QueryWrapper.class));
		verifyNoInteractions(api);
	}

	@Test
	void mergesOnlyMatchingTenantAndTraceWithBoundedColumnProjections() throws Exception {
		var permission = TraceLogController.class.getMethod("trace", String.class)
			.getAnnotation(SaCheckPermission.class);
		assertThat(permission.value()).containsExactly("sys:api-log:list", "sys:error-log:list");
		assertThat(permission.mode()).isEqualTo(SaMode.OR);
		assertThat(TenantPackageModules.gatedRouteNames("/system/log/trace/tr1"))
			.containsExactlyInAnyOrder("ApiLog", "ErrorLog");
		var first = new SysErrorLog();
		first.setId(1L);
		first.setCreateTime(LocalDateTime.of(2026, 1, 1, 12, 0));
		first.setMessage("e1");
		first.setExceptionClass("E1");
		first.setStatus(0);
		first.setStacktrace("s1");
		when(error.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(first));
		when(api.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(apiRow(2L)));
		var result = TenantContext.execute("t1", () -> controller.trace("  tr1 ").getData());
		assertThat(result.traceId()).isEqualTo("tr1");
		assertThat(result.allowedSources()).containsExactly("api", "error");
		assertThat(result.total()).isEqualTo(2);
		assertThat(result.truncated()).isFalse();
		assertThat(result.counts()).isEqualTo(new TraceLogService.Counts(0, 1, 1, 0, 0));
		assertThat(result.events()).extracting(TraceLogService.Event::source).containsExactly("error", "api");
		assertThat(result.events().getFirst().summary()).isEqualTo("e1");
		assertThat(result.events().getLast().durationMs()).isEqualTo(8L);
		var json = TestJson.prodJsonMapper().valueToTree(result);
		assertThat(json.path("events").get(0).path("timestamp").asText()).isEqualTo("2026-01-01 12:00:00");
		assertThat(json.path("events").get(0).path("durationMs").isNull()).isTrue();
		assertThat(json.toString()).doesNotContain("stacktrace", "params", "s1");
		var query = ArgumentCaptor.forClass(QueryWrapper.class);
		verify(api).selectListByQuery(query.capture());
		verify(error).selectListByQuery(query.capture());
		for (var q : query.getAllValues()) {
			String sql = q.from("logs").toSQL().toLowerCase().replace("`", "").replace("\"", "");
			assertThat(sql).contains("tenant_id", "'t1'", "trace_id", "'tr1'", "order by case when create_time is null then 1 else 0 end asc", "limit 50")
				.doesNotContain("stacktrace", "params", " like ");
		}
		verifyNoMoreInteractions(api, error);
	}

	@Test
	void databaseSortsNullsLastAndBreaksTiesByIdBeforeLimiting() throws Exception {
		auth.when(() -> StpUtil.hasPermission("sys:error-log:list")).thenReturn(false);
		try (var source = new SingleConnectionDataSource("jdbc:h2:mem:;MODE=MySQL;DEFAULT_NULL_ORDERING=LOW", true)) {
			var jdbc = new JdbcTemplate(source);
			jdbc.execute("create table logs(id bigint, create_time timestamp, tenant_id varchar, trace_id varchar,"
				+ " title varchar, status int, duration bigint, operator varchar, request_uri varchar,"
				+ " request_method varchar, error_msg varchar)");
			jdbc.update("insert into logs(id,create_time,tenant_id,trace_id)"
				+ " select 61-x, timestamp '2026-01-01 12:00:00','t1','v1' from system_range(1,50)");
			jdbc.update("insert into logs(id,tenant_id,trace_id) values (2,'t1','v1')");
			when(api.selectListByQuery(any(QueryWrapper.class))).thenAnswer(call -> {
				DialectFactory.setHintDbType(DbType.MYSQL);
				String sql;
				try {
					sql = call.<QueryWrapper>getArgument(0).from("logs").toSQL();
				} finally {
					DialectFactory.clearHintDbType();
				}
				return jdbc.query(sql, (rs, i) -> {
					var row = apiRow(rs.getLong("id"));
					row.setCreateTime(rs.getObject("create_time", LocalDateTime.class));
					return row;
				});
			});
			when(api.selectCountByQuery(any(QueryWrapper.class))).thenReturn(51L);
			var full = TenantContext.execute("t1", () -> service.timeline("v1"));
			assertThat(full.events()).extracting(TraceLogService.Event::id)
				.containsExactlyElementsOf(LongStream.rangeClosed(11, 60).boxed().toList());
			jdbc.update("update logs set create_time = null, id = 1 where id = 60");
			var partial = TenantContext.execute("t1", () -> service.timeline("v1"));
			assertThat(partial.events()).hasSize(50);
			assertThat(partial.events().get(48).id()).isEqualTo(59L);
			assertThat(partial.events().getLast().timestamp()).isNull();
			assertThat(partial.events().getLast().id()).isEqualTo(1L);
		}
	}

	@Test
	void fiftyIsNotTruncatedButFiftyOneIsAndMissingPackageNeverQueriesItsTable() {
		when(tenants.validateForPath("t1", "/system/error-log/page")).thenReturn("x");
		when(api.selectListByQuery(any(QueryWrapper.class)))
			.thenReturn(LongStream.rangeClosed(1, 50).mapToObj(TraceLogServiceTest::apiRow).toList());
		when(api.selectCountByQuery(any(QueryWrapper.class))).thenReturn(50L, 51L);
		assertThat(TenantContext.execute("t1", () -> service.timeline("tr1")).truncated()).isFalse();
		var result = TenantContext.execute("t1", () -> service.timeline("tr1"));
		assertThat(result.truncated()).isTrue();
		assertThat(result.total()).isEqualTo(51);
		assertThat(result.counts().api()).isEqualTo(51);
		assertThat(result.events()).hasSize(50);
		verifyNoInteractions(error);
	}

	@Test
	void rejectsBlankOversizeAndAllTenantViewBeforeAnyQuery() {
		for (String raw : List.of("", "  ", "x".repeat(129))) {
			assertThatThrownBy(() -> TenantContext.execute("t1", () -> service.timeline(raw)))
				.isInstanceOf(ServiceException.class).hasMessageContaining("128");
		}
		assertThatThrownBy(() -> TenantContext.ignore(() -> service.timeline("tr1")))
			.isInstanceOf(ServiceException.class).hasMessageContaining("租户");
		verifyNoInteractions(api, error, tenants);
		assertThat(TenantContext.execute("t1", () -> service.timeline("x".repeat(128))).events()).isEmpty();
	}

	private static SysApiLog apiRow(long id) {
		var row = new SysApiLog();
		row.setId(id);
		row.setCreateTime(LocalDateTime.of(2026, 1, 1, 12, 1));
		row.setDuration(8L);
		row.setStatus(200);
		row.setRequestMethod("GET");
		row.setRequestUri("/p1");
		return row;
	}
}
