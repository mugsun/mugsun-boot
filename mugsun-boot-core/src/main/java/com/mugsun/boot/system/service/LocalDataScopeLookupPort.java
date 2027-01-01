package com.mugsun.boot.system.service;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.common.constant.DataScopeConstants;
import com.mugsun.boot.datascope.spi.DataScopeLookupPort;
import com.mugsun.boot.datascope.spi.DataScopeRule;
import com.mugsun.boot.datascope.spi.UserDataScope;
import com.mugsun.boot.system.entity.SysDataScope;
import com.mugsun.boot.system.entity.SysDept;
import com.mugsun.boot.system.entity.SysRole;
import com.mugsun.boot.system.entity.SysRoleDept;
import com.mugsun.boot.system.entity.SysUser;
import com.mugsun.boot.system.entity.SysUserRole;
import com.mugsun.boot.system.mapper.SysDeptMapper;
import com.mugsun.boot.system.mapper.SysRoleDeptMapper;
import com.mugsun.boot.system.mapper.SysRoleMapper;
import com.mugsun.boot.system.mapper.SysUserMapper;
import com.mugsun.boot.system.mapper.SysUserRoleMapper;
import com.mugsun.boot.tenant.TenantContext;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 数据权限本地查库实现：单体版与微服务 system 服务内生效。
 */
@Service
public class LocalDataScopeLookupPort implements DataScopeLookupPort {

	private final SysUserMapper userMapper;
	private final SysUserRoleMapper userRoleMapper;
	private final SysRoleMapper roleMapper;
	private final SysRoleDeptMapper roleDeptMapper;
	private final SysDeptMapper deptMapper;
	private final DataScopeService dataScopeService;

	public LocalDataScopeLookupPort(SysUserMapper userMapper, SysUserRoleMapper userRoleMapper, SysRoleMapper roleMapper,
									SysRoleDeptMapper roleDeptMapper, SysDeptMapper deptMapper,
									DataScopeService dataScopeService) {
		this.userMapper = userMapper;
		this.userRoleMapper = userRoleMapper;
		this.roleMapper = roleMapper;
		this.roleDeptMapper = roleDeptMapper;
		this.deptMapper = deptMapper;
		this.dataScopeService = dataScopeService;
	}

	@Override
	public UserDataScope resolveUserScope(Long userId) {
		if (userId == null) {
			return new UserDataScope(null, null, Set.of(), List.of(), List.of(), List.of());
		}
		// 平台超管切入客户租户运维时，其 000000 租户角色不可见于目标租户库；仅当查询本人且通过超管会话鉴权时授予本租户全量数据范围
		if (TenantContext.isPlatformSuperAdmin()
			&& StpUtil.isLogin()
			&& String.valueOf(userId).equals(StpUtil.getLoginIdAsString())) {
			return allScope(userId);
		}
		SysUser user = userMapper.selectOneById(userId);
		List<Long> roleIds = userRoleMapper.selectListByQuery(QueryWrapper.create().eq("user_id", userId))
			.stream().map(SysUserRole::getRoleId).toList();
		List<SysRole> roles = roleIds.isEmpty() ? List.of() : roleMapper.selectListByIds(roleIds);
		return resolveScopes(userId, user == null ? null : user.getDeptId(), roleIds, roles);
	}

	/** 透视复用已按目标租户核验过的角色，既不读取操作者身份，也不切换线程权限上下文。 */
	public UserDataScope resolveTargetScope(SysUser user, boolean platformSuperAdmin, List<SysRole> roles) {
		if (platformSuperAdmin) {
			return allScope(user.getId());
		}
		return resolveScopes(user.getId(), user.getDeptId(), roles.stream().map(SysRole::getId).toList(), roles);
	}

	private static UserDataScope allScope(Long userId) {
		return new UserDataScope(userId, null, Set.of(DataScopeConstants.ALL), List.of(), List.of(), List.of());
	}

	private UserDataScope resolveScopes(Long userId, Long deptId, List<Long> roleIds, List<SysRole> roles) {
		Set<Integer> scopes = roles.stream().map(SysRole::getDataScope).filter(Objects::nonNull)
			.collect(Collectors.toCollection(LinkedHashSet::new));
		List<String> customSqls = roles.stream()
			.filter(r -> Integer.valueOf(DataScopeConstants.CUSTOM_SQL).equals(r.getDataScope()))
			.map(SysRole::getCustomSql).filter(s -> s != null && !s.isBlank()).toList();
		List<Long> customDeptIds = scopes.contains(DataScopeConstants.CUSTOM_DEPT) && !roleIds.isEmpty()
			? roleDeptMapper.selectListByQuery(QueryWrapper.create().in("role_id", roleIds))
				.stream().map(SysRoleDept::getDeptId).distinct().toList()
			: List.of();
		List<Long> subtreeDeptIds = scopes.contains(DataScopeConstants.DEPT_AND_CHILD) && deptId != null
			? subtreeDeptIds(deptId) : List.of();
		return new UserDataScope(userId, deptId, scopes, customDeptIds, subtreeDeptIds, customSqls);
	}

	@Override
	@org.springframework.transaction.annotation.Transactional(
		propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
	public List<DataScopeRule> listEnabledRules() {
		List<SysDataScope> rows = TenantContext.ignore(dataScopeService::listEnabled);
		return rows.stream()
			.map(row -> new DataScopeRule(
				row.getTableName(), row.getDeptColumn(), row.getUserColumn(),
				row.getScopeType() == null ? 1 : row.getScopeType()))
			.toList();
	}

	private List<Long> subtreeDeptIds(Long rootId) {
		List<SysDept> all = deptMapper.selectAll();
		Set<Long> result = new HashSet<>();
		Deque<Long> stack = new ArrayDeque<>();
		stack.push(rootId);
		result.add(rootId);
		while (!stack.isEmpty()) {
			Long cur = stack.pop();
			for (SysDept d : all) {
				if (cur.equals(d.getParentId()) && result.add(d.getId())) {
					stack.push(d.getId());
				}
			}
		}
		return new ArrayList<>(result);
	}
}
