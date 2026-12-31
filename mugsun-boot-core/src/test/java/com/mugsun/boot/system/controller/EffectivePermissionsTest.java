package com.mugsun.boot.system.controller;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.mugsun.boot.common.constant.DataScopeConstants;
import com.mugsun.boot.datascope.DataScope;
import com.mugsun.boot.datascope.DataScopeContext;
import com.mugsun.boot.support.TestJson;
import com.mugsun.boot.system.entity.*;
import com.mugsun.boot.system.mapper.*;
import com.mugsun.boot.system.payload.EffectivePermissions;
import com.mugsun.boot.system.service.*;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.boot.tenant.TenantValidator;
import com.mugsun.boot.tenant.TenantPackageModules;
import com.mugsun.boot.tenant.spi.TenantLookupPort;
import com.mugsun.boot.tenant.spi.TenantSnapshot;
import com.mugsun.core.lock.template.LockTemplate;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.query.QueryWrapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class EffectivePermissionsTest {

	private final SysUserMapper users = mock(SysUserMapper.class);
	private final SysUserRoleMapper bindings = mock(SysUserRoleMapper.class);
	private final SysRoleMapper roles = mock(SysRoleMapper.class);
	private final SysRoleMenuMapper menuLinks = mock(SysRoleMenuMapper.class);
	private final SysMenuMapper menus = mock(SysMenuMapper.class);
	private final SysRoleApiScopeMapper apiLinks = mock(SysRoleApiScopeMapper.class);
	private final ApiScopeService api = mock(ApiScopeService.class);
	private final DataScopeService data = mock(DataScopeService.class);
	private final ModuleMenuFilter modules = mock(ModuleMenuFilter.class);
	private final TenantLookupPort tenantLookup = mock(TenantLookupPort.class);
	private final TenantValidator tenants = new TenantValidator(tenantLookup, mock(LockTemplate.class));
	private final SysUserController controller = new SysUserController(users, null, null, bindings, roles,
		null, null, null, null, null, null, null, null, null);

	EffectivePermissionsTest() {
		controller.setEffectivePermissionService(new EffectivePermissionService(bindings, roles, menuLinks,
			menus, apiLinks, data, api, modules, tenants, new LocalDataScopeLookupPort(users, bindings, roles,
				mock(SysRoleDeptMapper.class), mock(SysDeptMapper.class), data)));
		when(modules.filter(anyList())).thenAnswer(call -> call.getArgument(0));
	}

	@Test
	void requiresScopedUserBeforeReadingAnyLinks() throws Exception {
		var method = SysUserController.class.getMethod("effectivePermissions", Long.class);
		assertThat(method.getAnnotation(SaCheckPermission.class).value()).containsExactly("sys:user:list");
		assertThat(method.isAnnotationPresent(DataScope.class)).isTrue();
		assertThatThrownBy(() -> TenantContext.ignore(() -> controller.effectivePermissions(1L)))
			.isInstanceOf(ServiceException.class).hasMessageContaining("租户");
		verifyNoInteractions(users);
		// 行级条件不匹配与跨租户都按同一个业务异常处理。
		when(users.selectOneByQuery(any(QueryWrapper.class))).thenReturn(null, user(1L, "t2"));
		for (int i = 0; i < 2; i++) {
			assertThatThrownBy(() -> TenantContext.execute("t1", () -> controller.effectivePermissions(1L)))
				.isInstanceOf(ServiceException.class).hasMessageContaining("用户不存在");
		}
		var query = ArgumentCaptor.forClass(QueryWrapper.class);
		verify(users, times(2)).selectOneByQuery(query.capture());
		assertThat(query.getValue().from("sys_user").toSQL()).contains("tenant_id", "'t1'").doesNotContain("password");
		verifyNoInteractions(bindings, roles, menus, menuLinks, apiLinks, api, data);
	}

	@Test
	void aggregatesSourcesByButtonAndScopeWithNoForeignOrDeletedRole() {
		long id = 9_007_199_254_740_993L;
		when(users.selectOneByQuery(any(QueryWrapper.class))).thenReturn(user(id, "t1"));
		when(bindings.selectListByQuery(any(QueryWrapper.class)))
			.thenReturn(List.of(binding(1), binding(2), binding(3), binding(4)));
		when(roles.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(
			role(1, "r1", "t1"), role(2, "r2", "t1"), role(3, "admin", "t2")));
		when(menuLinks.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(
			grant(1, 11), grant(2, 11), grant(1, 12), grant(1, 12), grant(2, 13), grant(3, 14), grant(4, 14)));
		SysMenu page = menu(11, 10, "C", "sys:user:list");
		page.setPath("/system/user");
		SysMenu shared = menu(15, 0, "C", null);
		shared.setIsPublic(1);
		when(menus.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(
			menu(10, 0, "M", null), page, menu(12, 11, "F", "sys:user:add"), menu(13, 11, "F", "sys:user:add"),
			menu(14, 11, "F", "sys:user:grant"), shared));
		when(data.listEnabled()).thenReturn(List.of(dataRule(7, 11L), dataRule(8, 99L), dataRule(9, null)));
		when(api.listEnabled()).thenReturn(List.of(apiRule(5), apiRule(6)));
		when(apiLinks.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(link(1, 5), link(2, 5), link(3, 6)));
		var result = TenantContext.execute("t1", () -> controller.effectivePermissions(id).getData());
		assertThat(result.roles()).extracting(EffectivePermissions.Role::roleCode).containsExactly("r1", "r2");
		assertThat(result.isSuperAdmin()).isFalse();
		assertThat(result.menus()).extracting(EffectivePermissions.Menu::id).containsExactly(10L, 11L, 15L);
		assertThat(result.menus().getFirst().sourceRoleNames()).containsExactly("r1", "r2");
		assertThat(result.menus().getLast().sourceRoleNames()).isEmpty();
		assertThat(result.permissions()).containsExactly(
			new EffectivePermissions.Permission("sys:user:add", "m12", List.of("r1", "r2")));
		assertThat(result.dataScopes()).extracting(EffectivePermissions.DataRule::id).containsExactly(7L, 9L);
		assertThat(result.dataScopes().getFirst().sourceRoleNames()).containsExactly("r1", "r2");
		assertThat(result.apiScopes()).singleElement().satisfies(rule -> {
			assertThat(rule.id()).isEqualTo(5);
			assertThat(rule.sourceRoleNames()).containsExactly("r1", "r2");
		});
		var json = TestJson.prodJsonMapper().valueToTree(result);
		assertThat(json.path("userId").isString()).isTrue();
		assertThat(json.path("userId").asText()).isEqualTo(Long.toString(id));
		assertThat(json.path("nickName").asText()).isEqualTo("n1");
		assertThat(json.has("isSuperAdmin")).isTrue();
		assertThat(json.path("roles").get(0).path("status").asInt()).isEqualTo(1);
		verify(menuLinks).selectListByQuery(any(QueryWrapper.class));
		verify(apiLinks).selectListByQuery(any(QueryWrapper.class));
	}

	@Test
	void adminWildcardRespectsTargetTenantPlatformAndModuleGates() {
		var job = menu(1, 0, "C", null);
		job.setPath("/system/job");
		var hidden = menu(3, 0, "C", null);
		var available = List.of(job, menu(2, 1, "F", "sys:job:run"));
		when(menus.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(job, available.get(1), hidden));
		when(modules.filter(anyList())).thenReturn(available);
		when(bindings.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(binding(1)));
		when(api.listEnabled()).thenReturn(List.of(apiRule(7)));
		for (String tenant : List.of("t1", "000000")) {
			when(users.selectOneByQuery(any(QueryWrapper.class))).thenReturn(user(1L, tenant));
			when(roles.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(role(1, "admin", tenant)));
			var result = TenantContext.execute(tenant, () -> controller.effectivePermissions(1L).getData());
			boolean platform = tenant.equals("000000");
			assertThat(result.isSuperAdmin()).isEqualTo(platform);
			assertThat(result.menus()).hasSize(platform ? 1 : 0);
			assertThat(result.permissions()).hasSize(platform ? 1 : 0);
			assertThat(result.apiScopes()).hasSize(platform ? 1 : 0);
		}
	}

	@Test
	void rolelessPlatformUserOnlySeesPublicPages() {
		when(users.selectOneByQuery(any(QueryWrapper.class))).thenReturn(user(1L, "000000"));
		SysMenu page = menu(1, 0, "C", null);
		page.setIsPublic(1);
		when(menus.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(page, menu(2, 1, "F", "p1")));
		var result = TenantContext.execute("000000", () -> controller.effectivePermissions(1L).getData());
		assertThat(result.isSuperAdmin()).isFalse();
		assertThat(result.menus()).hasSize(1);
		assertThat(result.permissions()).isEmpty();
		verifyNoInteractions(roles, menuLinks, apiLinks);
	}

	@Test
	void packageFiltersPagesBeforeParentAndButtonSourcesEvenForPublicPages() {
		var paths = List.of("/track/funnel", "/ai/model", "/gis/workspace", "/system/flow-def", "/system/user");
		var routes = List.of("TrackFunnel", "AiModel", "GisWorkspace", "FlowDef", "User");
		var siblings = Set.of("TrackApp", "AiPrompt", "GisLayer", "FlowTodo", "Role");
		when(tenantLookup.findByCode("t1")).thenReturn(new TenantSnapshot("t1", "t1", 1, null, 1L, null, null, null));
		when(users.selectOneByQuery(any(QueryWrapper.class))).thenReturn(user(1L, "t1"));
		when(bindings.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(binding(1)));
		when(roles.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(role(1, "r1", "t1")));
		when(menuLinks.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(grant(1, 2), grant(1, 3)));
		var root = menu(1, 0, "M", null);
		var page = menu(2, 1, "C", null);
		page.setIsPublic(1);
		var button = menu(3, 2, "F", "p1");
		when(menus.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(root, page, button));
		when(data.listEnabled()).thenReturn(List.of(dataRule(1L, 3L)));
		for (int i = 0; i < paths.size(); i++) {
			String path = paths.get(i);
			root.setPath(path.substring(0, path.lastIndexOf('/')));
			page.setPath(path);
			for (var keys : List.of(Set.<String>of(), siblings, Set.of(routes.get(i)))) {
				tenants.evictPackage(1L);
				when(tenantLookup.findPackageMenuKeys(1L)).thenReturn(keys);
				var snapshot = snapshot();
				boolean allowed = keys.contains(routes.get(i));
				assertThat(snapshot.menus()).as(path).hasSize(allowed ? 2 : 0);
				assertThat(snapshot.permissions()).as(path).hasSize(allowed ? 1 : 0);
				assertThat(snapshot.dataScopes()).as(path).hasSize(allowed ? 1 : 0);
				if (allowed) {
					assertThat(snapshot.permissions().getFirst().sourceRoleNames()).containsExactly("r1");
				}
			}
		}
		root.setParentId(2L);
		assertThat(snapshot().permissions()).isEmpty();
		assertThat(snapshot().menus()).isEmpty();
		assertThat(TenantPackageModules.gatedMenuRouteNames("/ai/app/design")).containsExactly("AiAppDesign");
		assertThat(TenantPackageModules.gatedMenuRouteNames("/system/track-event")).containsExactly("TrackEvent");
		assertThat(TenantPackageModules.gatedMenuRouteNames("/system/message")).isNull();
	}

	@Test
	void samePageDifferentRoleScopesAndOrUnionLeaveOperatorUntouched() {
		var self = role(1, "r1", "t1");
		self.setDataScope(DataScopeConstants.SELF);
		var dept = role(2, "r2", "t1");
		dept.setDataScope(DataScopeConstants.DEPT);
		bindPage(self, dept);
		when(roles.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(self), List.of(dept), List.of(self, dept));
		var unrestricted = dataRule(1, 11L);
		unrestricted.setTableName("u1");
		unrestricted.setScopeType(DataScopeConstants.ALL);
		when(data.listEnabled()).thenReturn(List.of(unrestricted));
		var operator = new DataScopeContext.Ctx(9L, 9L, Set.of(1), List.of(), List.of(), List.of());
		DataScopeContext.activate(operator);
		try {
			var first = snapshot();
			var second = snapshot();
			assertThat(first.menus().getFirst().id()).isEqualTo(second.menus().getFirst().id());
			assertThat(first.effectiveDataScope().effectiveScopeTypes()).containsExactly(4);
			assertThat(second.effectiveDataScope().effectiveScopeTypes()).containsExactly(2);
			var merged = snapshot().effectiveDataScope();
			assertThat(merged.roleScopes()).containsExactly(new EffectivePermissions.RoleScope(1L, "r1", 4),
				new EffectivePermissions.RoleScope(2L, "r2", 2));
			assertThat(merged.effectiveScopeTypes()).containsExactly(2, 4);
			assertThat(merged.restricted()).isTrue();
			assertThat(merged.tableScopes().getFirst().effectiveScopeTypes()).containsExactly(2, 4);
			assertThat(merged.tableScopes().getFirst().effectiveScopeType()).isNull();
			assertThat(DataScopeContext.current()).isSameAs(operator);
		} finally {
			DataScopeContext.clear();
		}
	}

	@Test
	void strictestTableNarrowsAllWithoutLeakingCustomSqlOrChangingLegacyRules() {
		var all = role(1, "r1", "t1");
		all.setDataScope(DataScopeConstants.ALL);
		var custom = role(2, "r2", "t1");
		custom.setDataScope(DataScopeConstants.CUSTOM_SQL);
		custom.setCustomSql("id = 17");
		bindPage(all, custom);
		assertThat(snapshot().effectiveDataScope().restricted()).isFalse();
		var strict = dataRule(1, 11L);
		strict.setScopeName("s1");
		strict.setTableName("U1");
		strict.setResourceCode("v1");
		var wider = dataRule(2, 11L);
		wider.setTableName("u1");
		wider.setScopeType(DataScopeConstants.DEPT);
		when(data.listEnabled()).thenReturn(List.of(strict, wider));
		var snapshot = snapshot();
		var scope = snapshot.effectiveDataScope();
		assertThat(scope.effectiveScopeTypes()).containsExactly(1);
		assertThat(scope.tableScopes()).containsExactly(new EffectivePermissions.TableScope("v1", "u1", 4, 4, List.of(4)));
		assertThat(scope.restricted()).isTrue();
		assertThat(scope.hasCustomSql()).isTrue();
		var json = TestJson.prodJsonMapper().valueToTree(snapshot);
		assertThat(json.path("dataScopes")).hasSize(2);
		assertThat(json.path("dataScopes").get(0).propertyNames())
			.containsExactlyInAnyOrder("id", "scopeName", "resourceCode", "scopeType", "sourceRoleNames");
		assertThat(json.path("effectiveDataScope").path("hasCustomSql").asBoolean()).isTrue();
		assertThat(json.toString()).doesNotContain("id = 17", "customSql");
	}

	private void bindPage(SysRole first, SysRole second) {
		var target = user(1, "t1");
		target.setDeptId(2L);
		when(users.selectOneByQuery(any(QueryWrapper.class))).thenReturn(target);
		when(bindings.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(binding(1), binding(2)));
		when(roles.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(first, second));
		when(menuLinks.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(grant(1, 11), grant(2, 11)));
		when(menus.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(menu(11, 0, "C", null)));
	}

	private EffectivePermissions snapshot() {
		return TenantContext.execute("t1", () -> controller.effectivePermissions(1L).getData());
	}

	private static SysUser user(long id, String tenant) {
		var row = new SysUser();
		row.setId(id);
		row.setUsername("u1");
		row.setNickname("n1");
		row.setTenantId(tenant);
		return row;
	}

	private static SysRole role(long id, String code, String tenant) {
		var row = new SysRole();
		row.setId(id);
		row.setRoleName(code);
		row.setRoleCode(code);
		row.setTenantId(tenant);
		return row;
	}

	private static SysUserRole binding(long role) {
		var row = new SysUserRole();
		row.setRoleId(role);
		return row;
	}

	private static SysRoleMenu grant(long role, long menu) {
		var row = new SysRoleMenu();
		row.setRoleId(role);
		row.setMenuId(menu);
		return row;
	}

	private static SysMenu menu(long id, long parent, String type, String permission) {
		var row = new SysMenu();
		row.setId(id);
		row.setParentId(parent);
		row.setMenuName("m" + id);
		row.setMenuType(type);
		row.setPermission(permission);
		return row;
	}

	private static SysDataScope dataRule(long id, Long menu) {
		var row = new SysDataScope();
		row.setId(id);
		row.setMenuId(menu);
		row.setScopeType(4);
		return row;
	}

	private static SysApiScope apiRule(long id) {
		var row = new SysApiScope();
		row.setId(id);
		row.setScopePath("/system/user/page");
		return row;
	}

	private static SysRoleApiScope link(long role, long rule) {
		var row = new SysRoleApiScope();
		row.setRoleId(role);
		row.setApiScopeId(rule);
		return row;
	}
}
