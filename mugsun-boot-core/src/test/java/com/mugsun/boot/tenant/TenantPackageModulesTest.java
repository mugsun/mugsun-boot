package com.mugsun.boot.tenant;

import com.mugsun.boot.gen.DdlService;
import com.mugsun.boot.online.OnlineService;
import com.mugsun.core.tool.exception.ServiceException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 租户平台门控、平台写保护、平台租户写保护、套餐门控、豁免规则与保护表清单全分支测试。
 */
class TenantPackageModulesTest {

	@Test
	void genAndDdlEndpointsArePlatformSuperAdminOnly() {
		for (String path : new String[] {
			"/system/gen",
			"/system/gen/datasource",
			"/system/gen/import",
			"/system/gen/ddl/create",
			"/system/gen/ddl/sync",
			"/system/gen/ai/confirm",
			"/system/gen-datasource/page",
			"/system/gen-datasource/save",
			"/system/gen-datasource/test",
			"/system/gen-scheme/list",
			"/system/security/compliance-report"
		}) {
			assertThat(TenantPackageModules.isPlatformOnly(path))
				.as("代码生成与动态建表入口必须仅平台超管可访问：" + path)
				.isTrue();
		}
		// 非平台专属与段前缀边界
		assertThat(TenantPackageModules.isPlatformOnly("/system/user/page")).isFalse();
		assertThat(TenantPackageModules.isPlatformOnly("/system/generation/list")).isFalse();
		assertThat(TenantPackageModules.isPlatformOnly("/system/feedback/submit")).isFalse();
	}

	@Test
	void platformWriteProtectsGlobalConfigButExemptsDictBatch() {
		assertThat(TenantPackageModules.isPlatformWrite("/system/menu")).isTrue();
		assertThat(TenantPackageModules.isPlatformWrite("/system/menu/submit")).isTrue();
		assertThat(TenantPackageModules.isPlatformWrite("/system/dict/save")).isTrue();
		assertThat(TenantPackageModules.isPlatformWrite("/system/param/submit")).isTrue();
		assertThat(TenantPackageModules.isPlatformWrite("/system/holiday/save")).isTrue();
		assertThat(TenantPackageModules.isPlatformWrite("/system/client/submit")).isTrue();

		// 字典运行时批量查询豁免写保护；业务字典按租户隔离不归入平台写保护
		assertThat(TenantPackageModules.isPlatformWrite("/system/dict/batch")).isFalse();
		assertThat(TenantPackageModules.isPlatformWrite("/system/dict-biz/batch")).isFalse();
		assertThat(TenantPackageModules.isPlatformWrite("/system/dict-biz/save")).isFalse();
		assertThat(TenantPackageModules.isPlatformWrite("/system/user/submit")).isFalse();
	}

	@Test
	void platformTenantWriteProtectsSharedContentButExemptsHelpView() {
		assertThat(TenantPackageModules.isPlatformTenantWrite("/system/region/submit")).isTrue();
		assertThat(TenantPackageModules.isPlatformTenantWrite("/system/help/submit")).isTrue();
		assertThat(TenantPackageModules.isPlatformTenantWrite("/system/changelog/submit")).isTrue();

		// 帮助浏览计数豁免；非平台内容路径返回 false
		assertThat(TenantPackageModules.isPlatformTenantWrite("/system/help/view")).isFalse();
		assertThat(TenantPackageModules.isPlatformTenantWrite("/system/help/view/123")).isFalse();
		assertThat(TenantPackageModules.isPlatformTenantWrite("/system/user/submit")).isFalse();
	}

	@Test
	void aiTrackOnlineFormGisAndSegmentBoundaryArePackageGated() {
		assertThat(TenantPackageModules.isPlatformOnly("/system/online-form/page")).isFalse();
		assertThat(TenantPackageModules.gatedRouteNames("/system/online-form/page")).contains("OnlineForm");
		assertThat(TenantPackageModules.gatedRouteNames("/system/form/page")).contains("FormDesigner");
		assertThat(TenantPackageModules.gatedRouteNames("/system/dict/list")).containsExactly("Dict");
		assertThat(TenantPackageModules.gatedRouteNames("/system/dict-biz/list")).containsExactly("DictBiz");
		assertThat(TenantPackageModules.gatedRouteNames("/system/user")).containsExactly("User");

		assertThat(TenantPackageModules.gatedRouteNames("/system/ai/app/page")).contains("Ai", "AiApp");
		assertThat(TenantPackageModules.gatedRouteNames("/system/ai/chat/send")).contains("AiAssistant");
		assertThat(TenantPackageModules.gatedRouteNames("/api/mcp")).containsExactlyInAnyOrder("Ai", "AiMcp");
		assertThat(TenantPackageModules.gatedRouteNames("/v1/chat/completions")).containsExactlyInAnyOrder("Ai", "AiSecret");
		assertThat(TenantPackageModules.gatedRouteNames("/system/track/app/list")).contains("Track", "TrackApp");
		assertThat(TenantPackageModules.gatedRouteNames("/system/track/error-issues/page")).contains("TrackErrorIssue");
		assertThat(TenantPackageModules.gatedRouteNames("/system/gis/layer/list")).contains("Gis", "GisLayer");
		assertThat(TenantPackageModules.gatedRouteNames("/system/oauth-client/page")).containsExactly("OauthClient");
		assertThat(TenantPackageModules.gatedRouteNames("/system/top-menu/list")).containsExactly("TopMenu");
		assertThat(TenantPackageModules.gatedRouteNames("/system/api-key-log/page")).containsExactly("ApiKey");
		assertThat(TenantPackageModules.gatedRouteNames("/system/api-log/page")).containsExactly("ApiLog");
		assertThat(TenantPackageModules.gatedRouteNames("/system/error-log/page")).containsExactly("ErrorLog");
		assertThat(TenantPackageModules.gatedRouteNames("/system/usual-log/page")).containsExactly("UsualLog");
		assertThat(TenantPackageModules.gatedRouteNames("/system/file/page")).containsExactly("Attach");
		assertThat(TenantPackageModules.gatedRouteNames("/system/customer/page")).containsExactly("Customer");

		// 未注册公共路径不受套餐限制
		assertThat(TenantPackageModules.gatedRouteNames("/system/unknown-public/list")).isNull();
	}

	@Test
	void helperSuffixesAndSharedPersonalPrefixesAreExemptFromPackageGate() {
		// 跨模块只读助手后缀（select / code-select / batch / tree / lazy-tree）
		assertThat(TenantPackageModules.gatedRouteNames("/system/user/select")).isNull();
		assertThat(TenantPackageModules.gatedRouteNames("/system/dict/code-select")).isNull();
		assertThat(TenantPackageModules.gatedRouteNames("/system/dict/batch")).isNull();
		assertThat(TenantPackageModules.gatedRouteNames("/system/dept/tree")).isNull();
		assertThat(TenantPackageModules.gatedRouteNames("/system/dept/lazy-tree")).isNull();
		// 同名非尾段不得被误判为助手后缀
		assertThat(TenantPackageModules.gatedRouteNames("/system/user/select/detail")).containsExactly("User");

		// 个人域与共享聚合读前缀豁免
		assertThat(TenantPackageModules.gatedRouteNames("/system/workbench/summary")).isNull();
		assertThat(TenantPackageModules.gatedRouteNames("/system/notice/my")).isNull();
		assertThat(TenantPackageModules.gatedRouteNames("/system/message/my")).isNull();
		assertThat(TenantPackageModules.gatedRouteNames("/system/message/unread-count")).isNull();
		assertThat(TenantPackageModules.gatedRouteNames("/system/feedback/submit")).isNull();
		assertThat(TenantPackageModules.gatedRouteNames("/system/flow/my-todo")).isNull();
		// 管理端点仍受管控，防止「给个人页=解锁管理接口」
		assertThat(TenantPackageModules.gatedRouteNames("/system/notice/page")).containsExactly("Notice");
		assertThat(TenantPackageModules.gatedRouteNames("/system/message/page")).containsExactly("MessageSend");
	}

	@Test
	void gisTablesAndGenConfigAreProtectedInBothDdlAndOnlineServices() {
		for (String table : new String[] {"gis_map_provider", "gis_feature", "gis_layer", "gis_scene", "gen_config", "gen_table", "gen_column"}) {
			assertThat(DdlService.isProtectedTable(table)).as("DdlService 应保护：" + table).isTrue();
			assertThat(OnlineService.isRuntimeProtectedTable(table)).as("OnlineService 应保护：" + table).isTrue();
			assertThatThrownBy(() -> DdlService.guardNotProtected(table))
				.isInstanceOf(ServiceException.class)
				.hasMessageContaining("受保护的系统表");
		}
	}
}
