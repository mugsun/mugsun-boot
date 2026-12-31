package com.mugsun.boot.system.payload;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/** 用户生效授权快照。Long 采用全局 SafeNumberModule 的安全整数约定。 */
public record EffectivePermissions(Long userId, String username, String nickName,
								   @JsonProperty("isSuperAdmin") boolean isSuperAdmin,
								   List<Role> roles, List<Menu> menus, List<Permission> permissions,
								   List<DataRule> dataScopes, List<ApiRule> apiScopes,
								   EffectiveDataScope effectiveDataScope) {

	public record EffectiveDataScope(List<RoleScope> roleScopes, List<Integer> effectiveScopeTypes,
									 List<TableScope> tableScopes, boolean restricted, boolean hasCustomSql) {
	}

	public record RoleScope(Long roleId, String roleName, Integer scopeType) {
	}

	/** 多个范围按 OR 生效时保留完整集合，单值字段仅表示确实能归为一个编码的情况。 */
	public record TableScope(String resourceCode, String tableName, Integer configuredScopeType,
							 Integer effectiveScopeType, List<Integer> effectiveScopeTypes) {
	}

	public record Role(Long id, String roleName, String roleCode, int status) {
	}

	public record Menu(Long id, Long parentId, String name, String path, String perms, String menuType,
					   List<String> sourceRoleNames) {
	}

	public record Permission(String perm, String menuName, List<String> sourceRoleNames) {
	}

	public record DataRule(Long id, String scopeName, String resourceCode, Integer scopeType,
						   List<String> sourceRoleNames) {
	}

	public record ApiRule(Long id, String scopeName, String resourceCode, String scopePath,
						  List<String> sourceRoleNames) {
	}
}
