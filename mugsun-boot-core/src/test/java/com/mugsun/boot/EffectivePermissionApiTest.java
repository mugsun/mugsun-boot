package com.mugsun.boot;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

/** 同一平台会话经真实路由、权限拦截、租户插件及生产 Jackson 核对前端读接口契约。 */
class EffectivePermissionApiTest extends AbstractIntegrationTest {

	@Test
	void readsPlatformUserAndWorkbenchWithItsGrantedOperations() {
		String session = loginAdmin();
		JsonNode page = data("/system/user/page?username=admin", session);
		JsonNode user = page.path("records").valueStream()
			.filter(row -> "admin".equals(row.path("username").asText())).findFirst().orElseThrow();
		JsonNode snapshot = data("/system/user/" + user.path("id").asText() + "/effective-permissions", session);
		assertThat(snapshot.path("isSuperAdmin").asBoolean()).isTrue();
		assertThat(snapshot.path("userId").asText()).isEqualTo(user.path("id").asText());
		assertThat(snapshot.path("roles").size()).isPositive();
		assertThat(snapshot.path("menus").size()).isPositive();
		assertThat(snapshot.path("permissions").size()).isPositive();
		assertThat(snapshot.path("dataScopes").isArray()).isTrue();
		JsonNode scope = snapshot.path("effectiveDataScope");
		assertThat(scope.path("effectiveScopeTypes").get(0).asInt()).isEqualTo(1);
		assertThat(scope.path("roleScopes").isArray()).isTrue();
		assertThat(scope.path("tableScopes").isArray()).isTrue();
		assertThat(scope.toString()).doesNotContain("customSql");
		assertThat(snapshot.path("apiScopes").isArray()).isTrue();

		JsonNode overview = data("/system/workbench/overview?days=14", session);
		assertThat(overview.path("activityDays").asInt()).isEqualTo(14);
		assertThat(overview.path("charts").path("activity7d")).hasSize(14);
		assertThat(overview.path("pendingTodoCount")).isEqualTo(overview.path("todoCount"));
		assertThat(overview.path("unreadNoticeCount")).isEqualTo(overview.path("noticeUnread"));

		JsonNode cron = data("/system/job/cron-preview?expression=bad", session);
		assertThat(cron.path("valid").asBoolean(true)).isFalse();
		assertThat(cron.path("error").asText()).isNotBlank();
	}

	@Test
	void traceCountsAndEventsStayInTheSelectedTenantEvenForPlatformAdmin() {
		String session = loginAdmin();
		String traceId = "tr1-" + System.nanoTime();
		try {
			jdbc.update("insert into sys_api_log(id, tenant_id, trace_id, create_time, title) "
				+ "select -x, '000000', ?, timestamp '2026-01-01 12:01:00', 'a1' from generate_series(1,51) as x", traceId);
			jdbc.update("insert into sys_api_log(id, tenant_id, trace_id, title) values (-52, 't2', ?, 'a2')", traceId);
			jdbc.update("insert into sys_error_log(id, tenant_id, trace_id, create_time, message) values "
				+ "(-1, '000000', ?, timestamp '2026-01-01 12:00:00', 'e1'), (-2, 't2', ?, null, 'e2')", traceId, traceId);
			JsonNode trace = data("/system/log/trace/" + traceId, session);
			assertThat(trace.path("traceId").asText()).isEqualTo(traceId);
			assertThat(trace.path("counts").path("api").asInt()).isEqualTo(51);
			assertThat(trace.path("counts").path("error").asInt()).isEqualTo(1);
			assertThat(trace.path("total").asInt()).isEqualTo(52);
			assertThat(trace.path("truncated").asBoolean()).isTrue();
			assertThat(trace.path("events")).hasSize(51);
			assertThat(trace.path("events").get(0).path("summary").asText()).isEqualTo("e1");
			assertThat(trace.path("events").toString()).doesNotContain("a2", "e2");
		} finally {
			jdbc.update("delete from sys_api_log where trace_id = ?", traceId);
			jdbc.update("delete from sys_error_log where trace_id = ?", traceId);
		}
	}

	private JsonNode data(String path, String session) {
		JsonNode result = readBody(get(path, session));
		assertThat(result.path("code").asInt()).as(path).isEqualTo(200);
		return result.path("data");
	}
}
