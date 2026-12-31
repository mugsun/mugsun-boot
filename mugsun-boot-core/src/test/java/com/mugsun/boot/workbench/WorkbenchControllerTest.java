package com.mugsun.boot.workbench;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.app.AppTodoReader;
import com.mugsun.boot.log.spi.WorkbenchLogPort;
import com.mugsun.boot.support.TestJson;
import com.mugsun.boot.system.service.NoticeReadService;
import com.mugsun.boot.system.service.NoticeViewer;
import com.mugsun.boot.system.spi.OrgDirectoryPort;
import com.mugsun.boot.system.spi.OverviewCounts;
import com.mugsun.boot.system.spi.SystemAnalyticsPort;
import com.mugsun.boot.system.spi.UserProfile;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.boot.tenant.TenantValidator;
import com.mugsun.boot.tenant.spi.TenantSnapshot;
import com.mugsun.boot.workbench.mapper.SysWorkbenchShortcutMapper;
import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.exception.ServiceException;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@link WorkbenchController} 单元测试：校验概览接口后向兼容字段、全部新增字段、租户隔离、
 * 超管与普通租户权限边界及可选子查询降级容错。
 */
class WorkbenchControllerTest {

	private final SysWorkbenchShortcutMapper shortcutMapper = mock(SysWorkbenchShortcutMapper.class);
	private final ObjectMapper objectMapper = TestJson.prodJsonMapper();
	private final SystemAnalyticsPort analyticsPort = mock(SystemAnalyticsPort.class);
	private final AppTodoReader appTodoReader = mock(AppTodoReader.class);
	private final NoticeReadService noticeReadService = mock(NoticeReadService.class);
	private final WorkbenchLogPort workbenchLogPort = mock(WorkbenchLogPort.class);
	private final OrgDirectoryPort orgDirectoryPort = mock(OrgDirectoryPort.class);
	private final TenantValidator tenantValidator = mock(TenantValidator.class);

	private final WorkbenchController controller = new WorkbenchController(
		shortcutMapper, objectMapper, analyticsPort, appTodoReader,
		noticeReadService, workbenchLogPort, orgDirectoryPort, tenantValidator);

	@Test
	@SuppressWarnings("unchecked")
	void superAdminOverviewReturnsAllBackwardCompatibleAndAdditiveFields() throws Exception {
		List<Map<String, Object>> activity = sampleActivity7d(LocalDate.of(2026, 12, 27), 4L, 19L);
		List<Map<String, Object>> userStatus = List.of(Map.of("name", "启用", "key", "enabled", "value", 12L));
		List<Map<String, Object>> tenantUser = List.of(Map.of("name", "平台租户", "key", "000000", "value", 12L));
		List<Map<String, Object>> deptUser = List.of(Map.of("name", "研发部", "key", "101", "value", 8L));
		Map<String, Object> lastLogin = Map.of(
			"loginTime", "2026-12-26 18:20:00",
			"ip", "10.0.0.1",
			"loginLocation", "杭州",
			"browser", "Chrome",
			"os", "Linux");
		List<Map<String, Object>> recentOps = List.of(Map.of(
			"title", "修改角色",
			"requestMethod", "PUT",
			"status", 1,
			"duration", 15L,
			"createTime", "2026-12-27 10:15:00"));

		when(analyticsPort.overviewCounts(null)).thenReturn(new OverviewCounts(12L, 4L, 3L));
		when(analyticsPort.queryDataset("user_status", null, Map.of())).thenReturn(userStatus);
		when(analyticsPort.queryDataset("tenant_user", null, Map.of("labelTenant", "true"))).thenReturn(tenantUser);
		when(analyticsPort.queryDataset("dept_user", null, Map.of("limit", "8"))).thenReturn(deptUser);
		when(appTodoReader.countOf(1L)).thenReturn(2L);
		when(noticeReadService.unreadCount(any())).thenReturn(5L);
		when(workbenchLogPort.activity7d(null)).thenReturn(activity);
		when(orgDirectoryPort.findUserById(1L)).thenReturn(
			new UserProfile(1L, "admin", "超管", null, null, null, 1, "000000", 0));
		when(tenantValidator.loadTenant("000000")).thenReturn(
			new TenantSnapshot("000000", "平台租户", 1, null, null, null, null, null));
		when(workbenchLogPort.myLastLogin("admin", "000000")).thenReturn(lastLogin);
		when(workbenchLogPort.myRecentOps("1", null, 6)).thenReturn(recentOps);

		try (MockedStatic<TenantContext> tc = mockStatic(TenantContext.class);
			 MockedStatic<StpUtil> stp = mockStatic(StpUtil.class)) {
			tc.when(TenantContext::isPlatformSuperAdmin).thenReturn(true);
			tc.when(TenantContext::current).thenReturn(null);
			stp.when(StpUtil::getLoginIdAsLong).thenReturn(1L);
			stp.when(() -> StpUtil.hasPermission("sys:notice:manage")).thenReturn(true);

			R<Map<String, Object>> resp = controller.overview();
			assertThat(resp.isSuccess()).isTrue();
			Map<String, Object> data = resp.getData();

			// 既有字段 100% 兼容
			assertThat(data)
				.containsEntry("userCount", 12L)
				.containsEntry("deptCount", 4L)
				.containsEntry("roleCount", 3L)
				.containsEntry("todoCount", 2L)
				.containsEntry("noticeUnread", 5L)
				.containsEntry("pendingTodoCount", 2L)
				.containsEntry("unreadNoticeCount", 5L)
				.containsEntry("activityDays", 7)
				// 新增字段：直接复用 activity7d 最后一天，零额外查询
				.containsEntry("todayLoginCount", 4L)
				.containsEntry("todayOperCount", 19L)
				.containsEntry("currentTenantId", "000000")
				.containsEntry("currentTenantName", "平台租户")
				.containsEntry("tenantViewAll", true)
				.containsEntry("myLastLogin", lastLogin)
				.containsEntry("myRecentOps", recentOps);

			Map<String, Object> charts = (Map<String, Object>) data.get("charts");
			assertThat(charts)
				.containsEntry("userStatus", userStatus)
				.containsEntry("tenantUser", tenantUser)
				.containsEntry("deptUser", deptUser)
				.containsEntry("activity7d", activity);

			// 验证仅查一次 activity7d（todayLoginCount / todayOperCount 零额外查询）
			verify(workbenchLogPort, times(1)).activity7d(null);

			// 生产同构 Jackson 序列化验证
			JsonNode json = objectMapper.readTree(objectMapper.writeValueAsString(resp));
			assertThat(json.path("data").path("todayLoginCount").asLong()).isEqualTo(4L);
			assertThat(json.path("data").path("todayOperCount").asLong()).isEqualTo(19L);
			assertThat(json.path("data").path("charts").path("activity7d")).hasSize(7);
			assertThat(json.path("data").path("charts").path("deptUser").get(0).path("name").asText()).isEqualTo("研发部");
			assertThat(json.path("data").path("myLastLogin").path("browser").asText()).isEqualTo("Chrome");
			assertThat(json.path("data").path("myRecentOps").get(0).path("title").asText()).isEqualTo("修改角色");
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	void tenantUserOverviewOmitsTenantUserChartAndScopesAllQueriesToTenant() {
		List<Map<String, Object>> activity = sampleActivity7d(LocalDate.of(2026, 12, 27), 2L, 7L);
		when(analyticsPort.overviewCounts("100001")).thenReturn(new OverviewCounts(5L, 2L, 1L));
		when(analyticsPort.queryDataset("user_status", "100001", Map.of())).thenReturn(List.of());
		when(analyticsPort.queryDataset("dept_user", "100001", Map.of("limit", "8"))).thenReturn(List.of());
		when(appTodoReader.countOf(99L)).thenReturn(0L);
		when(noticeReadService.unreadCount(any())).thenReturn(0L);
		when(workbenchLogPort.activity7d("100001")).thenReturn(activity);
		when(orgDirectoryPort.findUserById(99L)).thenReturn(
			new UserProfile(99L, "bob", "Bob", 10L, null, null, 1, "100001", 0));
		when(tenantValidator.loadTenant("100001")).thenReturn(
			new TenantSnapshot("100001", "华东智造", 1, null, null, null, null, null));
		when(workbenchLogPort.myLastLogin("bob", "100001")).thenReturn(null);
		when(workbenchLogPort.myRecentOps("99", "100001", 6)).thenReturn(List.of());

		try (MockedStatic<TenantContext> tc = mockStatic(TenantContext.class);
			 MockedStatic<StpUtil> stp = mockStatic(StpUtil.class)) {
			tc.when(TenantContext::isPlatformSuperAdmin).thenReturn(false);
			tc.when(TenantContext::current).thenReturn("100001");
			stp.when(StpUtil::getLoginIdAsLong).thenReturn(99L);
			stp.when(() -> StpUtil.hasPermission("sys:notice:manage")).thenReturn(false);

			R<Map<String, Object>> resp = controller.overview();
			Map<String, Object> data = resp.getData();
			Map<String, Object> charts = (Map<String, Object>) data.get("charts");

			assertThat(charts).doesNotContainKey("tenantUser");
			assertThat(charts).containsKeys("userStatus", "deptUser", "activity7d");
			assertThat(data)
				.containsEntry("todayLoginCount", 2L)
				.containsEntry("todayOperCount", 7L)
				.containsEntry("currentTenantId", "100001")
				.containsEntry("currentTenantName", "华东智造")
				.containsEntry("tenantViewAll", false)
				.containsEntry("myLastLogin", null)
				.containsEntry("myRecentOps", List.of());

			verify(analyticsPort, never()).queryDataset(eq("tenant_user"), any(), any());
			verify(analyticsPort).queryDataset("dept_user", "100001", Map.of("limit", "8"));
			verify(workbenchLogPort).activity7d("100001");
			verify(workbenchLogPort).myLastLogin("bob", "100001");
			verify(workbenchLogPort).myRecentOps("99", "100001", 6);
		}
	}

	@Test
	void nonSuperAdminWithoutTenantContextFailsClosed() {
		try (MockedStatic<TenantContext> tc = mockStatic(TenantContext.class)) {
			tc.when(TenantContext::isPlatformSuperAdmin).thenReturn(false);
			tc.when(TenantContext::current).thenReturn(null);

			assertThatThrownBy(controller::overview)
				.isInstanceOf(ServiceException.class)
				.hasMessageContaining("缺少租户上下文");
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	void optionalSubQueryFailuresDegradeGracefullyWithoutBreakingOverview() {
		when(analyticsPort.overviewCounts("100001")).thenReturn(new OverviewCounts(3L, 1L, 1L));
		when(analyticsPort.queryDataset("user_status", "100001", Map.of())).thenReturn(List.of());
		when(analyticsPort.queryDataset("dept_user", "100001", Map.of("limit", "8")))
			.thenThrow(new RuntimeException("dept query down"));
		when(appTodoReader.countOf(7L)).thenThrow(new RuntimeException("flow down"));
		when(noticeReadService.unreadCount(any())).thenReturn(1L);
		when(workbenchLogPort.activity7d("100001")).thenThrow(new RuntimeException("log down"));
		when(orgDirectoryPort.findUserById(7L)).thenThrow(new RuntimeException("org down"));
		when(workbenchLogPort.myRecentOps("7", "100001", 6)).thenThrow(new RuntimeException("oper down"));

		try (MockedStatic<TenantContext> tc = mockStatic(TenantContext.class);
			 MockedStatic<StpUtil> stp = mockStatic(StpUtil.class)) {
			tc.when(TenantContext::isPlatformSuperAdmin).thenReturn(false);
			tc.when(TenantContext::current).thenReturn("100001");
			stp.when(StpUtil::getLoginIdAsLong).thenReturn(7L);
			stp.when(() -> StpUtil.hasPermission("sys:notice:manage")).thenReturn(false);

			R<Map<String, Object>> resp = controller.overview();
			assertThat(resp.isSuccess()).isTrue();
			Map<String, Object> data = resp.getData();
			Map<String, Object> charts = (Map<String, Object>) data.get("charts");

			assertThat(data)
				.containsEntry("todoCount", 0L)
				.containsEntry("todayLoginCount", 0L)
				.containsEntry("todayOperCount", 0L)
				.containsEntry("myLastLogin", null)
				.containsEntry("myRecentOps", List.of());
			assertThat((List<?>) charts.get("deptUser")).isEmpty();
			assertThat((List<?>) charts.get("activity7d")).hasSize(7);
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	void deptUserListIsCappedAtTopEight() {
		List<Map<String, Object>> tenDepts = new ArrayList<>();
		for (int i = 1; i <= 10; i++) {
			tenDepts.add(Map.of("name", "部门" + i, "key", String.valueOf(i), "value", 20L - i));
		}
		when(analyticsPort.overviewCounts("100001")).thenReturn(new OverviewCounts(50L, 10L, 2L));
		when(analyticsPort.queryDataset("user_status", "100001", Map.of())).thenReturn(List.of());
		when(analyticsPort.queryDataset("dept_user", "100001", Map.of("limit", "8"))).thenReturn(tenDepts);
		when(appTodoReader.countOf(1L)).thenReturn(0L);
		when(noticeReadService.unreadCount(any())).thenReturn(0L);
		when(workbenchLogPort.activity7d("100001")).thenReturn(sampleActivity7d(LocalDate.of(2026, 12, 27), 0L, 0L));
		when(orgDirectoryPort.findUserById(1L)).thenReturn(null);
		when(workbenchLogPort.myRecentOps("1", "100001", 6)).thenReturn(List.of());

		try (MockedStatic<TenantContext> tc = mockStatic(TenantContext.class);
			 MockedStatic<StpUtil> stp = mockStatic(StpUtil.class)) {
			tc.when(TenantContext::isPlatformSuperAdmin).thenReturn(false);
			tc.when(TenantContext::current).thenReturn("100001");
			stp.when(StpUtil::getLoginIdAsLong).thenReturn(1L);
			stp.when(() -> StpUtil.hasPermission("sys:notice:manage")).thenReturn(false);

			Map<String, Object> charts = (Map<String, Object>) controller.overview().getData().get("charts");
			List<Map<String, Object>> deptUser = (List<Map<String, Object>>) charts.get("deptUser");
			assertThat(deptUser).hasSize(8);
			assertThat(deptUser.get(7)).containsEntry("name", "部门8");
		}
	}

	@Test
	void longWindowsUseExactPersonalCountsAndKeepOldKeys() {
		when(analyticsPort.overviewCounts("t1")).thenReturn(new OverviewCounts(1L, 1L, 1L));
		when(appTodoReader.countOf(9L)).thenReturn(701L);
		when(noticeReadService.unreadCount(new NoticeViewer(9L, false))).thenReturn(87L);
		List<Map<String, Object>> trend = new ArrayList<>();
		for (int i = 0; i < 14; i++) {
			trend.add(Map.of("date", LocalDate.now().minusDays(13 - i).toString(), "operCount", i, "loginCount", i + 1));
		}
		when(workbenchLogPort.activity("t1", 14)).thenReturn(trend);
		when(workbenchLogPort.activity("t1", 30)).thenThrow(new IllegalStateException());
		try (MockedStatic<StpUtil> stp = mockStatic(StpUtil.class)) {
			stp.when(StpUtil::getLoginIdAsLong).thenReturn(9L);
			var data = TenantContext.execute("t1", () -> controller.overview(14).getData());
			assertThat(data).containsEntry("pendingTodoCount", 701L).containsEntry("todoCount", 701L)
				.containsEntry("unreadNoticeCount", 87L).containsEntry("noticeUnread", 87L)
				.containsEntry("activityDays", 14).containsEntry("todayLoginCount", 14L).containsEntry("todayOperCount", 13L);
			verify(appTodoReader).countOf(9L);
			verify(appTodoReader, never()).listOf(9L);
			verify(noticeReadService).unreadCount(new NoticeViewer(9L, false));
			var fallback = TenantContext.execute("t1", () -> controller.overview(30).getData());
			assertThat(fallback).containsEntry("activityDays", 30).containsEntry("todayLoginCount", 0L);
			assertThat(objectMapper.valueToTree(fallback).path("charts").path("activity7d")).hasSize(30);
			verify(workbenchLogPort).activity("t1", 30);
		}
	}

	@Test
	void mvcAcceptsMissingOrMalformedWindowAndWhitelistsDays() throws Exception {
		var mvc = MockMvcBuilders.standaloneSetup(controller).build();
		when(analyticsPort.overviewCounts("t1")).thenReturn(new OverviewCounts(1L, 1L, 1L));
		try (MockedStatic<StpUtil> stp = mockStatic(StpUtil.class)) {
			stp.when(StpUtil::getLoginIdAsLong).thenReturn(9L);
			TenantContext.set("t1");
			for (String raw : List.of("", "abc", "-1", "0", "15", "999999999999", "7", "14", "30")) {
				var request = get("/system/workbench/overview");
				if (!raw.isEmpty()) {
					request.param("days", raw);
				}
				var response = mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse();
				JsonNode data = objectMapper.readTree(response.getContentAsByteArray()).path("data");
				int expected = raw.equals("14") ? 14 : raw.equals("30") ? 30 : 7;
				assertThat(data.path("activityDays").asInt()).as(raw).isEqualTo(expected);
				assertThat(data.path("charts").path("activity7d")).hasSize(expected);
			}
		} finally {
			TenantContext.clear();
		}
	}

	private static List<Map<String, Object>> sampleActivity7d(LocalDate today, long todayLogin, long todayOper) {
		List<Map<String, Object>> list = new ArrayList<>(7);
		LocalDate start = today.minusDays(6);
		for (int i = 0; i < 7; i++) {
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("date", start.plusDays(i).toString());
			item.put("loginCount", i == 6 ? todayLogin : i);
			item.put("operCount", i == 6 ? todayOper : i * 2L);
			list.add(item);
		}
		return list;
	}
}
