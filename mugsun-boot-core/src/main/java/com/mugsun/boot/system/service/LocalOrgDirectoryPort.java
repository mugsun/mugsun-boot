package com.mugsun.boot.system.service;

import com.mugsun.boot.common.constant.RoleConstants;
import com.mugsun.boot.common.mask.FieldMaskConfig;
import com.mugsun.boot.config.BizTables;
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
import com.mybatisflex.core.row.Db;
import com.mybatisflex.core.row.Row;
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

	@Override
	public List<Long> findUserIdsByRole(String roleCode, String tenantId) {
		if (roleCode == null || roleCode.isBlank()) {
			return List.of();
		}
		// 只收启用账号：停用账号登不上，若算进会签人数，在职的人投完也到不了比例，流程停在节点上（与查管理员那条一致）
		List<Row> rows = tenantId == null || tenantId.isBlank()
			? Db.selectListBySql("select u.id as \"v\" from " + BizTables.of("sys_user") + " u "
				+ "join " + BizTables.of("sys_user_role") + " ur on ur.user_id = u.id and ur.is_deleted = 0 "
				+ "join " + BizTables.of("sys_role") + " r on r.id = ur.role_id and r.is_deleted = 0 "
				+ "where r.role_code = ? and u.is_deleted = 0 and u.status = 1", roleCode)
			: Db.selectListBySql("select u.id as \"v\" from " + BizTables.of("sys_user") + " u "
				+ "join " + BizTables.of("sys_user_role") + " ur on ur.user_id = u.id and ur.is_deleted = 0 "
				+ "join " + BizTables.of("sys_role") + " r on r.id = ur.role_id and r.is_deleted = 0 "
				+ "where r.role_code = ? and u.is_deleted = 0 and u.status = 1 and u.tenant_id = ?", roleCode, tenantId);
		return extractLongIds(rows);
	}

	@Override
	public List<Long> findUserIdsByDept(Long deptId, String tenantId) {
		if (deptId == null) {
			return List.of();
		}
		List<Row> rows = tenantId == null || tenantId.isBlank()
			? Db.selectListBySql("select id as \"v\" from " + BizTables.of("sys_user")
				+ " where dept_id = ? and is_deleted = 0 and status = 1", deptId)
			: Db.selectListBySql("select id as \"v\" from " + BizTables.of("sys_user")
				+ " where dept_id = ? and is_deleted = 0 and status = 1 and tenant_id = ?", deptId, tenantId);
		return extractLongIds(rows);
	}

	@Override
	public List<Long> findUserIdsByPost(Long postId, String tenantId) {
		if (postId == null) {
			return List.of();
		}
		List<Row> rows = tenantId == null || tenantId.isBlank()
			? Db.selectListBySql("select id as \"v\" from " + BizTables.of("sys_user")
				+ " where post_id = ? and is_deleted = 0 and status = 1", postId)
			: Db.selectListBySql("select id as \"v\" from " + BizTables.of("sys_user")
				+ " where post_id = ? and is_deleted = 0 and status = 1 and tenant_id = ?", postId, tenantId);
		return extractLongIds(rows);
	}

	@Override
	public List<Long> findDeptLeaderIdsByUser(Long userId) {
		if (userId == null) {
			return List.of();
		}
		List<Row> rows = Db.selectListBySql("select d.leader_id as \"v\" from " + BizTables.of("sys_user") + " u "
			+ "join " + BizTables.of("sys_dept") + " d on d.id = u.dept_id and d.is_deleted = 0 "
			+ "join " + BizTables.of("sys_user") + " lu on lu.id = d.leader_id and lu.is_deleted = 0 and lu.status = 1 "
			+ "where u.id = ? and u.is_deleted = 0 and d.leader_id is not null", userId);
		return extractLongIds(rows);
	}

	@Override
	public boolean existsUserInTenant(Long userId, String tenantId) {
		if (userId == null || tenantId == null || tenantId.isBlank()) {
			return false;
		}
		return TenantContext.ignore(() -> userMapper.selectCountByQuery(
			QueryWrapper.create().eq("id", userId).eq("tenant_id", tenantId))) > 0;
	}

	@Override
	public List<Long> findUserIdsByTenant(String tenantId) {
		if (tenantId == null || tenantId.isBlank()) {
			return List.of();
		}
		return TenantContext.ignore(() -> userMapper.selectListByQuery(
				QueryWrapper.create().select("id").eq("tenant_id", tenantId))
			.stream().map(SysUser::getId).toList());
	}

	@Override
	public Map<Long, String> findUsernamesByIds(Collection<Long> userIds) {
		if (userIds == null || userIds.isEmpty()) {
			return Map.of();
		}
		Map<Long, String> map = new HashMap<>();
		TenantContext.ignore(() -> userMapper.selectListByQuery(QueryWrapper.create().in("id", userIds)))
			.forEach(u -> map.put(u.getId(), u.getUsername()));
		return map;
	}

	private static List<Long> extractLongIds(List<Row> rows) {
		return rows.stream()
			.map(r -> {
				Long v = r.getLong("v");
				return v != null ? v : r.getLong("V");
			})
			.filter(java.util.Objects::nonNull)
			.distinct()
			.toList();
	}

	private static UserProfile toProfile(SysUser u) {
		if (u == null) {
			return null;
		}
		return new UserProfile(
			u.getId(), u.getUsername(), u.getNickname(), u.getDeptId(),
			FieldMaskConfig.USER_PHONE.mask(u.getPhone()), u.getEmail(), u.getStatus(),
			u.getTenantId(), u.getMustChangePassword());
	}

	private static String likeOf(String raw) {
		String v = raw.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
		return "%" + v + "%";
	}
}
