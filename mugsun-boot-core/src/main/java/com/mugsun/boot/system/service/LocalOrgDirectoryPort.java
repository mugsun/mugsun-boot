package com.mugsun.boot.system.service;

import com.mugsun.boot.common.constant.RoleConstants;
import com.mugsun.boot.system.entity.SysDept;
import com.mugsun.boot.system.entity.SysRole;
import com.mugsun.boot.system.entity.SysUser;
import com.mugsun.boot.system.entity.SysUserRole;
import com.mugsun.boot.system.mapper.SysDeptMapper;
import com.mugsun.boot.system.mapper.SysRoleMapper;
import com.mugsun.boot.system.mapper.SysUserMapper;
import com.mugsun.boot.system.mapper.SysUserRoleMapper;
import com.mugsun.boot.system.spi.OrgDirectoryPort;
import com.mugsun.boot.system.spi.UserOption;
import com.mugsun.boot.system.spi.UserProfile;
import com.mugsun.boot.tenant.TenantContext;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 组织与用户目录本地实现：直查 sys_user / sys_dept / sys_role / sys_user_role。
 */
@Service
public class LocalOrgDirectoryPort implements OrgDirectoryPort {

	private final SysUserMapper userMapper;
	private final SysDeptMapper deptMapper;
	private final SysRoleMapper roleMapper;
	private final SysUserRoleMapper userRoleMapper;

	public LocalOrgDirectoryPort(SysUserMapper userMapper, SysDeptMapper deptMapper,
								 SysRoleMapper roleMapper, SysUserRoleMapper userRoleMapper) {
		this.userMapper = userMapper;
		this.deptMapper = deptMapper;
		this.roleMapper = roleMapper;
		this.userRoleMapper = userRoleMapper;
	}

	@Override
	public UserProfile findUserById(Long userId) {
		if (userId == null) {
			return null;
		}
		SysUser user = TenantContext.ignore(() -> userMapper.selectOneById(userId));
		return toProfile(user);
	}

	@Override
	public Map<Long, UserProfile> findUsersByIds(Collection<Long> userIds) {
		if (userIds == null || userIds.isEmpty()) {
			return Map.of();
		}
		return userMapper.selectListByIds(userIds).stream()
			.collect(Collectors.toMap(SysUser::getId, LocalOrgDirectoryPort::toProfile, (a, b) -> a));
	}

	@Override
	public Map<Long, String> findDisplayNamesByIds(Collection<Long> userIds) {
		Map<Long, String> names = new HashMap<>();
		if (userIds == null || userIds.isEmpty()) {
			return names;
		}
		userMapper.selectListByQuery(QueryWrapper.create().in("id", userIds)).forEach(u -> names.put(
			u.getId(),
			u.getNickname() == null || u.getNickname().isBlank() ? u.getUsername() : u.getNickname()));
		return names;
	}

	@Override
	public List<Long> findUserIdsByKeyword(String keyword) {
		if (keyword == null || keyword.isBlank()) {
			return List.of();
		}
		String like = likeOf(keyword);
		return userMapper.selectListByQuery(QueryWrapper.create()
				.and("(username LIKE ? OR nickname LIKE ?)", like, like))
			.stream().map(SysUser::getId).toList();
	}

	@Override
	public List<UserOption> searchUserOptions(String keyword, List<Long> ids) {
		return userMapper.selectListByQuery(UserSelectOptions.query(keyword, ids)).stream()
			.map(u -> {
				String nickname = u.getNickname() == null ? "" : u.getNickname().trim();
				String label = (nickname.isEmpty() ? u.getUsername() : nickname) + "（" + u.getUsername() + "）";
				return new UserOption(u.getId(), label);
			})
			.toList();
	}

	@Override
	public Map<Long, String> findDeptNamesByIds(Collection<Long> deptIds) {
		if (deptIds == null || deptIds.isEmpty()) {
			return Map.of();
		}
		return deptMapper.selectListByIds(deptIds).stream()
			.collect(Collectors.toMap(SysDept::getId, SysDept::getDeptName, (a, b) -> a));
	}

	@Override
	public List<Long> findActiveAdminUserIds(String tenantId) {
		if (tenantId == null || tenantId.isBlank()) {
			return List.of();
		}
		return TenantContext.execute(tenantId, () -> {
			List<SysRole> roles = roleMapper.selectListByQuery(
				QueryWrapper.create().eq("role_code", RoleConstants.ADMIN));
			if (roles.isEmpty()) {
				return List.of();
			}
			List<Long> roleIds = roles.stream().map(SysRole::getId).toList();
			List<Long> userIds = userRoleMapper.selectListByQuery(QueryWrapper.create().in("role_id", roleIds))
				.stream().map(SysUserRole::getUserId).distinct().toList();
			if (userIds.isEmpty()) {
				return List.of();
			}
			return userMapper.selectListByQuery(QueryWrapper.create().in("id", userIds).eq("status", 1))
				.stream().map(SysUser::getId).toList();
		});
	}

	private static UserProfile toProfile(SysUser u) {
		if (u == null) {
			return null;
		}
		return new UserProfile(
			u.getId(), u.getUsername(), u.getNickname(), u.getDeptId(),
			u.getPhone(), u.getEmail(), u.getStatus(), u.getTenantId(), u.getMustChangePassword());
	}

	private static String likeOf(String raw) {
		String v = raw.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
		return "%" + v + "%";
	}
}
