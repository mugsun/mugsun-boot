package com.mugsun.boot.system.service;

import com.mugsun.boot.common.constant.DataScopeConstants;
import com.mugsun.boot.common.constant.RoleConstants;
import com.mugsun.boot.common.constant.TenantConstants;
import com.mugsun.boot.datascope.DataScopeEngine;
import com.mugsun.boot.datascope.DataScopeRuleIndex;
import com.mugsun.boot.system.entity.SysApiScope;
import com.mugsun.boot.system.entity.SysDataScope;
import com.mugsun.boot.system.entity.SysMenu;
import com.mugsun.boot.system.entity.SysRole;
import com.mugsun.boot.system.entity.SysRoleApiScope;
import com.mugsun.boot.system.entity.SysRoleMenu;
import com.mugsun.boot.system.entity.SysUser;
import com.mugsun.boot.system.entity.SysUserRole;
import com.mugsun.boot.system.mapper.SysMenuMapper;
import com.mugsun.boot.system.mapper.SysRoleApiScopeMapper;
import com.mugsun.boot.system.mapper.SysRoleMapper;
import com.mugsun.boot.system.mapper.SysRoleMenuMapper;
import com.mugsun.boot.system.mapper.SysUserRoleMapper;
import com.mugsun.boot.system.payload.EffectivePermissions;
import com.mugsun.boot.system.payload.EffectivePermissions.ApiRule;
import com.mugsun.boot.system.payload.EffectivePermissions.DataRule;
import com.mugsun.boot.system.payload.EffectivePermissions.EffectiveDataScope;
import com.mugsun.boot.system.payload.EffectivePermissions.RoleScope;
import com.mugsun.boot.system.payload.EffectivePermissions.TableScope;
import com.mugsun.boot.system.payload.EffectivePermissions.Menu;
import com.mugsun.boot.system.payload.EffectivePermissions.Permission;
import com.mugsun.boot.system.payload.EffectivePermissions.Role;
import com.mugsun.boot.tenant.TenantPackageModules;
import com.mugsun.boot.tenant.TenantValidator;
import com.mugsun.boot.tenant.spi.TenantSnapshot;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/** 只为已通过用户详情行级校验的目标生成授权快照，所有关联均按集合查询。 */
@Service
public class EffectivePermissionService {

	private final SysUserRoleMapper userRoles;
	private final SysRoleMapper roles;
	private final SysRoleMenuMapper roleMenus;
	private final SysMenuMapper menus;
	private final SysRoleApiScopeMapper roleApis;
	private final DataScopeService dataScopes;
	private final ApiScopeService apiScopes;
	private final ModuleMenuFilter modules;
	private final TenantValidator tenants;
	private final LocalDataScopeLookupPort scopeLookup;

	public EffectivePermissionService(SysUserRoleMapper userRoles, SysRoleMapper roles, SysRoleMenuMapper roleMenus,
			SysMenuMapper menus, SysRoleApiScopeMapper roleApis, DataScopeService dataScopes,
			ApiScopeService apiScopes, ModuleMenuFilter modules, TenantValidator tenants, LocalDataScopeLookupPort scopeLookup) {
		this.userRoles = userRoles;
		this.roles = roles;
		this.roleMenus = roleMenus;
		this.menus = menus;
		this.roleApis = roleApis;
		this.dataScopes = dataScopes;
		this.apiScopes = apiScopes;
		this.modules = modules;
		this.tenants = tenants;
		this.scopeLookup = scopeLookup;
	}

	public EffectivePermissions resolve(SysUser user) {
		List<SysRole> targetRoles = rolesOf(user);
		Map<Long, Role> bound = new LinkedHashMap<>();
		for (SysRole role : targetRoles) {
			bound.put(role.getId(), new Role(role.getId(), role.getRoleName(), role.getRoleCode(), 1));
		}
		List<String> admins = bound.values().stream().filter(r -> RoleConstants.ADMIN.equals(r.roleCode()))
			.map(Role::roleName).toList();
		boolean platform = TenantConstants.DEFAULT_TENANT_ID.equals(user.getTenantId());
		boolean superAdmin = platform && !admins.isEmpty();
		TenantSnapshot tenant = platform ? null : tenants.loadTenant(user.getTenantId());

		Map<Long, Set<String>> grants = new HashMap<>();
		if (!bound.isEmpty()) {
			for (SysRoleMenu link : roleMenus.selectListByQuery(QueryWrapper.create().in("role_id", bound.keySet()))) {
				addSource(grants, link.getMenuId(), bound.get(link.getRoleId()));
			}
		}
		List<SysMenu> available = modules.filter(menus.selectListByQuery(QueryWrapper.create()
			.orderBy("sort", true).orderBy("id", true)));
		Map<Long, SysMenu> byId = new HashMap<>();
		available.forEach(m -> byId.put(m.getId(), m));
		Map<Long, Set<String>> visible = new LinkedHashMap<>();
		Map<String, String> buttonNames = new LinkedHashMap<>();
		Map<String, Set<String>> buttonSources = new HashMap<>();
		for (SysMenu menu : available) {
			Set<String> sources = new TreeSet<>(admins);
			sources.addAll(grants.getOrDefault(menu.getId(), Set.of()));
			List<SysMenu> chain = ModuleMenuFilter.ancestry(menu, byId);
			if (chain.isEmpty() || (!superAdmin && chain.stream().anyMatch(m -> !allowed(m, tenant)))) {
				continue;
			}
			if ("F".equals(menu.getMenuType())) {
				String code = menu.getPermission();
				if (!sources.isEmpty() && code != null && !code.isBlank()) {
					buttonNames.putIfAbsent(code, menu.getMenuName());
					buttonSources.computeIfAbsent(code, k -> new TreeSet<>()).addAll(sources);
					visible.put(menu.getId(), sources);
				}
			} else if ("C".equals(menu.getMenuType()) && (!sources.isEmpty() || Integer.valueOf(1).equals(menu.getIsPublic()))) {
				// 公共页面不授予按钮；补齐父目录时只继承可见来源，不向下传播权限。
				for (SysMenu cur : chain) {
					Set<String> names = visible.computeIfAbsent(cur.getId(), k -> new TreeSet<>());
					names.addAll(sources);
					names.addAll(grants.getOrDefault(cur.getId(), Set.of()));
				}
			}
		}
		List<Menu> routes = available.stream()
			.filter(m -> !"F".equals(m.getMenuType()) && visible.containsKey(m.getId()))
			.map(m -> new Menu(m.getId(), m.getParentId(), m.getMenuName(), m.getPath(), m.getPermission(),
				m.getMenuType(), List.copyOf(visible.get(m.getId())))).toList();
		List<Permission> buttons = buttonNames.entrySet().stream()
			.map(e -> new Permission(e.getKey(), e.getValue(), List.copyOf(buttonSources.get(e.getKey())))).toList();
		List<SysDataScope> enabled = dataScopes.listEnabled();
		return new EffectivePermissions(user.getId(), user.getUsername(), user.getNickname(), superAdmin,
			List.copyOf(bound.values()), routes, buttons, dataRules(enabled, visible), apiRules(bound, superAdmin, admins, tenant),
			effectiveScope(user, superAdmin, targetRoles, enabled));
	}

	private List<SysRole> rolesOf(SysUser user) {
		List<Long> ids = userRoles.selectListByQuery(QueryWrapper.create().eq("user_id", user.getId()))
			.stream().map(SysUserRole::getRoleId).filter(Objects::nonNull).distinct().toList();
		if (ids.isEmpty()) {
			return List.of();
		}
		// sys_role 由 Flex 排除逻辑删除，中间表无 tenant_id，须复核角色租户。
		return roles.selectListByQuery(QueryWrapper.create().in("id", ids)
				.eq("tenant_id", user.getTenantId()).orderBy("id", true)).stream()
			.filter(role -> user.getTenantId().equals(role.getTenantId())).toList();
	}

	private EffectiveDataScope effectiveScope(SysUser user, boolean superAdmin, List<SysRole> targetRoles,
											  List<SysDataScope> enabled) {
		var target = scopeLookup.resolveTargetScope(user, superAdmin, targetRoles);
		List<RoleScope> roleScopes = targetRoles.stream()
			.map(r -> new RoleScope(r.getId(), r.getRoleName(), r.getDataScope())).toList();
		// 表规则在运行时不按菜单过滤。仅旧版 dataScopes 按可见菜单解释来源。
		var rules = DataScopeRuleIndex.strictest(enabled, SysDataScope::getTableName,
			EffectivePermissionService::configuredScope);
		List<TableScope> tables = rules.entrySet().stream().sorted(Map.Entry.comparingByKey()).map(entry -> {
			SysDataScope rule = entry.getValue();
			int configured = configuredScope(rule);
			List<Integer> types = effectiveTypes(DataScopeEngine.narrow(target.scopes(), configured));
			return new TableScope(rule.getResourceCode(), entry.getKey(), configured,
				types.size() == 1 ? types.getFirst() : null, types);
		}).toList();
		boolean restricted = !target.scopes().contains(DataScopeConstants.ALL)
			|| tables.stream().anyMatch(t -> !t.effectiveScopeTypes().contains(DataScopeConstants.ALL));
		return new EffectiveDataScope(roleScopes, effectiveTypes(target.scopes()), tables, restricted,
			!target.customSqls().isEmpty());
	}

	private static int configuredScope(SysDataScope rule) {
		return rule.getScopeType() == null ? DataScopeConstants.ALL : rule.getScopeType();
	}

	private static List<Integer> effectiveTypes(Set<Integer> scopes) {
		return scopes.contains(DataScopeConstants.ALL) ? List.of(DataScopeConstants.ALL) : scopes.stream().sorted().toList();
	}

	private boolean allowed(SysMenu menu, TenantSnapshot tenant) {
		String path = menu.getPath();
		String component = menu.getComponent();
		return (component == null || !TenantPackageModules.isPlatformOnly(component))
			&& (path == null || !TenantPackageModules.isPlatformOnly(path))
			&& tenants.validateMenuPackage(tenant, path == null || path.isBlank() ? component : path) == null;
	}

	private List<DataRule> dataRules(List<SysDataScope> enabled, Map<Long, Set<String>> visible) {
		// 表级规则没有角色关联表；菜单关联规则按页面来源解释，全局规则没有角色来源。
		return enabled.stream()
			.filter(r -> r.getMenuId() == null || visible.containsKey(r.getMenuId()))
			.sorted(Comparator.comparing(SysDataScope::getId))
			.map(r -> new DataRule(r.getId(), r.getScopeName(), r.getResourceCode(), r.getScopeType(),
				List.copyOf(visible.getOrDefault(r.getMenuId(), Set.of())))).toList();
	}

	private List<ApiRule> apiRules(Map<Long, Role> bound, boolean superAdmin, List<String> admins, TenantSnapshot tenant) {
		if (bound.isEmpty()) {
			return List.of();
		}
		Map<Long, Set<String>> grants = new HashMap<>();
		for (SysRoleApiScope link : roleApis.selectListByQuery(QueryWrapper.create().in("role_id", bound.keySet()))) {
			addSource(grants, link.getApiScopeId(), bound.get(link.getRoleId()));
		}
		List<ApiRule> result = new ArrayList<>();
		for (SysApiScope rule : apiScopes.listEnabled()) {
			String path = rule.getScopePath();
			if (path == null || (!superAdmin && (!grants.containsKey(rule.getId())
					|| TenantPackageModules.isPlatformOnly(path) || tenants.validatePackage(tenant, path) != null))) {
				continue;
			}
			Set<String> names = new TreeSet<>(grants.getOrDefault(rule.getId(), Set.of()));
			if (superAdmin) {
				names.addAll(admins);
			}
			result.add(new ApiRule(rule.getId(), rule.getScopeName(), rule.getResourceCode(), path, List.copyOf(names)));
		}
		result.sort(Comparator.comparing(ApiRule::id));
		return result;
	}

	private static void addSource(Map<Long, Set<String>> grants, Long id, Role role) {
		if (role != null && id != null) {
			grants.computeIfAbsent(id, k -> new TreeSet<>()).add(role.roleName());
		}
	}
}
