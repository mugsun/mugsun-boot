package com.mugsun.boot.system.service;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.common.constant.DataScopeConstants;
import com.mugsun.boot.datascope.spi.UserDataScope;
import com.mugsun.boot.system.entity.SysRole;
import com.mugsun.boot.system.entity.SysUser;
import com.mugsun.boot.system.entity.SysUserRole;
import com.mugsun.boot.system.mapper.SysDeptMapper;
import com.mugsun.boot.system.mapper.SysRoleDeptMapper;
import com.mugsun.boot.system.mapper.SysRoleMapper;
import com.mugsun.boot.system.mapper.SysUserMapper;
import com.mugsun.boot.system.mapper.SysUserRoleMapper;
import com.mugsun.boot.tenant.TenantContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * 验证平台超管切入客户租户时 {@link LocalDataScopeLookupPort#resolveUserScope(Long)} 不被跨租户角色表误判空范围，
 * 且普通租户用户与非本人查询严格受限于本租户角色数据范围。
 */
class LocalDataScopeLookupPortTest {

	@Test
	@DisplayName("平台超管切入客户租户查本人范围：即使当前租户查不到 000000 角色行也返回 ALL")
	void platformSuperAdminSwitchedTenantGetsAllScope() {
		SysUserMapper userMapper = mock(SysUserMapper.class);
		SysUserRoleMapper userRoleMapper = mock(SysUserRoleMapper.class);
		SysRoleMapper roleMapper = mock(SysRoleMapper.class);
		when(userMapper.selectOneById(1L)).thenReturn(null);
		when(userRoleMapper.selectListByQuery(any())).thenReturn(List.of());

		LocalDataScopeLookupPort port = new LocalDataScopeLookupPort(
			userMapper, userRoleMapper, roleMapper,
			mock(SysRoleDeptMapper.class), mock(SysDeptMapper.class), mock(DataScopeService.class));

		try (MockedStatic<TenantContext> tc = mockStatic(TenantContext.class);
			 MockedStatic<StpUtil> stp = mockStatic(StpUtil.class)) {
			tc.when(TenantContext::isPlatformSuperAdmin).thenReturn(true);
			stp.when(StpUtil::isLogin).thenReturn(true);
			stp.when(StpUtil::getLoginIdAsString).thenReturn("1");

			UserDataScope scope = port.resolveUserScope(1L);
			assertThat(scope.scopes()).containsExactly(DataScopeConstants.ALL);
		}
	}

	@Test
	@DisplayName("平台超管会话内查询他人 userId 不得提权为 ALL")
	void platformSuperAdminDoesNotEscalateOtherUserId() {
		SysUserMapper userMapper = mock(SysUserMapper.class);
		SysUserRoleMapper userRoleMapper = mock(SysUserRoleMapper.class);
		SysRoleMapper roleMapper = mock(SysRoleMapper.class);
		SysUser other = new SysUser();
		other.setId(200L);
		other.setDeptId(10L);
		when(userMapper.selectOneById(200L)).thenReturn(other);
		SysUserRole ur = new SysUserRole();
		ur.setUserId(200L);
		ur.setRoleId(20L);
		when(userRoleMapper.selectListByQuery(any())).thenReturn(List.of(ur));
		SysRole role = new SysRole();
		role.setId(20L);
		role.setDataScope(DataScopeConstants.DEPT);
		when(roleMapper.selectListByIds(List.of(20L))).thenReturn(List.of(role));

		LocalDataScopeLookupPort port = new LocalDataScopeLookupPort(
			userMapper, userRoleMapper, roleMapper,
			mock(SysRoleDeptMapper.class), mock(SysDeptMapper.class), mock(DataScopeService.class));

		try (MockedStatic<TenantContext> tc = mockStatic(TenantContext.class);
			 MockedStatic<StpUtil> stp = mockStatic(StpUtil.class)) {
			tc.when(TenantContext::isPlatformSuperAdmin).thenReturn(true);
			stp.when(StpUtil::isLogin).thenReturn(true);
			stp.when(StpUtil::getLoginIdAsString).thenReturn("1");

			UserDataScope scope = port.resolveUserScope(200L);
			assertThat(scope.scopes()).containsExactly(DataScopeConstants.DEPT);
			assertThat(scope.deptId()).isEqualTo(10L);
		}
	}

	@Test
	@DisplayName("完整覆盖 null userId、未登录不提权、CUSTOM_SQL/CUSTOM_DEPT/DEPT_AND_CHILD 子树与规则列表映射")
	void fullCoverageOfScopesSubtreeAndEnabledRules() {
		SysUserMapper userMapper = mock(SysUserMapper.class);
		SysUserRoleMapper userRoleMapper = mock(SysUserRoleMapper.class);
		SysRoleMapper roleMapper = mock(SysRoleMapper.class);
		SysRoleDeptMapper roleDeptMapper = mock(SysRoleDeptMapper.class);
		SysDeptMapper deptMapper = mock(SysDeptMapper.class);
		DataScopeService dataScopeService = mock(DataScopeService.class);

		LocalDataScopeLookupPort port = new LocalDataScopeLookupPort(
			userMapper, userRoleMapper, roleMapper, roleDeptMapper, deptMapper, dataScopeService);

		// 1) null userId 直接返回空范围
		UserDataScope nullScope = port.resolveUserScope(null);
		assertThat(nullScope.userId()).isNull();
		assertThat(nullScope.scopes()).isEmpty();

		// 2) 未登录时即使 isPlatformSuperAdmin 为 true 也绝不放行 ALL
		SysUser u = new SysUser();
		u.setId(5L);
		u.setDeptId(100L);
		when(userMapper.selectOneById(5L)).thenReturn(u);
		SysUserRole ur1 = new SysUserRole();
		ur1.setUserId(5L);
		ur1.setRoleId(1L);
		SysUserRole ur2 = new SysUserRole();
		ur2.setUserId(5L);
		ur2.setRoleId(2L);
		SysUserRole ur3 = new SysUserRole();
		ur3.setUserId(5L);
		ur3.setRoleId(3L);
		when(userRoleMapper.selectListByQuery(any())).thenReturn(List.of(ur1, ur2, ur3));

		SysRole r1 = new SysRole();
		r1.setId(1L);
		r1.setDataScope(DataScopeConstants.CUSTOM_SQL);
		r1.setCustomSql("dept_id = 100");
		SysRole r2 = new SysRole();
		r2.setId(2L);
		r2.setDataScope(DataScopeConstants.CUSTOM_DEPT);
		r2.setCustomSql("   ");
		SysRole r3 = new SysRole();
		r3.setId(3L);
		r3.setDataScope(DataScopeConstants.DEPT_AND_CHILD);
		when(roleMapper.selectListByIds(List.of(1L, 2L, 3L))).thenReturn(List.of(r1, r2, r3));

		com.mugsun.boot.system.entity.SysRoleDept rd1 = new com.mugsun.boot.system.entity.SysRoleDept();
		rd1.setDeptId(300L);
		com.mugsun.boot.system.entity.SysRoleDept rd2 = new com.mugsun.boot.system.entity.SysRoleDept();
		rd2.setDeptId(300L);
		when(roleDeptMapper.selectListByQuery(any())).thenReturn(List.of(rd1, rd2));

		com.mugsun.boot.system.entity.SysDept root = new com.mugsun.boot.system.entity.SysDept();
		root.setId(100L);
		root.setParentId(0L);
		com.mugsun.boot.system.entity.SysDept child = new com.mugsun.boot.system.entity.SysDept();
		child.setId(101L);
		child.setParentId(100L);
		com.mugsun.boot.system.entity.SysDept grand = new com.mugsun.boot.system.entity.SysDept();
		grand.setId(102L);
		grand.setParentId(101L);
		com.mugsun.boot.system.entity.SysDept unrelated = new com.mugsun.boot.system.entity.SysDept();
		unrelated.setId(200L);
		unrelated.setParentId(0L);
		when(deptMapper.selectAll()).thenReturn(List.of(root, child, grand, unrelated));

		try (MockedStatic<TenantContext> tc = mockStatic(TenantContext.class);
			 MockedStatic<StpUtil> stp = mockStatic(StpUtil.class)) {
			tc.when(TenantContext::isPlatformSuperAdmin).thenReturn(true);
			stp.when(StpUtil::isLogin).thenReturn(false);

			UserDataScope scope = port.resolveUserScope(5L);
			assertThat(scope.userId()).isEqualTo(5L);
			assertThat(scope.deptId()).isEqualTo(100L);
			assertThat(scope.scopes()).containsExactly(
				DataScopeConstants.CUSTOM_SQL, DataScopeConstants.CUSTOM_DEPT, DataScopeConstants.DEPT_AND_CHILD);
			assertThat(scope.customSqls()).containsExactly("dept_id = 100");
			assertThat(scope.customDeptIds()).containsExactly(300L);
			assertThat(scope.subtreeDeptIds()).containsExactlyInAnyOrder(100L, 101L, 102L);
		}

		// 3) listEnabledRules 默认 scopeType=1 与原值保留
		com.mugsun.boot.system.entity.SysDataScope ds1 = new com.mugsun.boot.system.entity.SysDataScope();
		ds1.setTableName("sys_user");
		ds1.setDeptColumn("dept_id");
		ds1.setUserColumn("create_by");
		ds1.setScopeType(null);
		com.mugsun.boot.system.entity.SysDataScope ds2 = new com.mugsun.boot.system.entity.SysDataScope();
		ds2.setTableName("sys_order");
		ds2.setDeptColumn("dept_id");
		ds2.setUserColumn("owner_id");
		ds2.setScopeType(2);
		when(dataScopeService.listEnabled()).thenReturn(List.of(ds1, ds2));

		var rules = port.listEnabledRules();
		assertThat(rules).hasSize(2);
		assertThat(rules.get(0).tableName()).isEqualTo("sys_user");
		assertThat(rules.get(0).scopeType()).isEqualTo(1);
		assertThat(rules.get(1).tableName()).isEqualTo("sys_order");
		assertThat(rules.get(1).scopeType()).isEqualTo(2);
	}
}
