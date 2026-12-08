package com.mugsun.boot.system.service;

import com.mugsun.boot.common.constant.RoleConstants;
import com.mugsun.boot.security.spi.PermissionLookupPort;
import com.mugsun.boot.system.entity.SysMenu;
import com.mugsun.boot.system.entity.SysRole;
import com.mugsun.boot.system.entity.SysRoleMenu;
import com.mugsun.boot.system.entity.SysUserRole;
import com.mugsun.boot.system.mapper.SysMenuMapper;
import com.mugsun.boot.system.mapper.SysRoleMapper;
import com.mugsun.boot.system.mapper.SysRoleMenuMapper;
import com.mugsun.boot.system.mapper.SysUserRoleMapper;
import com.mugsun.boot.tenant.TenantContext;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

/**
 * RBAC 权限与角色本地查库实现：单体版与微服务 system 服务内生效。
 */
@Service
public class LocalPermissionLookupPort implements PermissionLookupPort {

	private final SysUserRoleMapper userRoleMapper;
	private final SysRoleMapper roleMapper;
	private final SysRoleMenuMapper roleMenuMapper;
	private final SysMenuMapper menuMapper;

	public LocalPermissionLookupPort(SysUserRoleMapper userRoleMapper, SysRoleMapper roleMapper,
									 SysRoleMenuMapper roleMenuMapper, SysMenuMapper menuMapper) {
		this.userRoleMapper = userRoleMapper;
		this.roleMapper = roleMapper;
		this.roleMenuMapper = roleMenuMapper;
		this.menuMapper = menuMapper;
	}

	@Override
	public List<String> findPermissions(Long userId) {
		if (userId == null) {
			return Collections.emptyList();
		}
		return TenantContext.ignore(() -> {
			List<Long> roleIds = roleIdsOf(userId);
			if (roleIds.isEmpty()) {
				return Collections.emptyList();
			}
			List<SysRole> roles = roleMapper.selectListByIds(roleIds);
			if (roles.stream().anyMatch(r -> RoleConstants.ADMIN.equals(r.getRoleCode()))) {
				return List.of("*");
			}
			List<Long> menuIds = roleMenuMapper.selectListByQuery(QueryWrapper.create().in("role_id", roleIds))
				.stream().map(SysRoleMenu::getMenuId).collect(Collectors.toList());
			if (menuIds.isEmpty()) {
				return Collections.emptyList();
			}
			return menuMapper.selectListByIds(menuIds).stream()
				.map(SysMenu::getPermission)
				.filter(p -> p != null && !p.isBlank())
				.collect(Collectors.toList());
		});
	}

	@Override
	public List<String> findRoles(Long userId) {
		if (userId == null) {
			return Collections.emptyList();
		}
		return TenantContext.ignore(() -> {
			List<Long> roleIds = roleIdsOf(userId);
			if (roleIds.isEmpty()) {
				return Collections.emptyList();
			}
			return roleMapper.selectListByIds(roleIds).stream()
				.map(SysRole::getRoleCode)
				.collect(Collectors.toList());
		});
	}

	private List<Long> roleIdsOf(Long userId) {
		return userRoleMapper.selectListByQuery(QueryWrapper.create().eq("user_id", userId))
			.stream().map(SysUserRole::getRoleId).collect(Collectors.toList());
	}
}
