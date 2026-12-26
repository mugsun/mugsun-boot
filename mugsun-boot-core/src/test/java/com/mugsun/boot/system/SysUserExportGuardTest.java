package com.mugsun.boot.system;

import cn.idev.excel.FastExcel;
import com.mugsun.boot.auth.LoginLockService;
import com.mugsun.boot.log.AuditService;
import com.mugsun.boot.log.UsualLogService;
import com.mugsun.boot.notify.api.NotifySendApi;
import com.mugsun.boot.security.SecurityPolicyService;
import com.mugsun.boot.system.controller.SysUserController;
import com.mugsun.boot.system.entity.SysUser;
import com.mugsun.boot.system.excel.SysUserExportExcel;
import com.mugsun.boot.system.mapper.SysDeptMapper;
import com.mugsun.boot.system.mapper.SysPostMapper;
import com.mugsun.boot.system.mapper.SysRoleMapper;
import com.mugsun.boot.system.mapper.SysUserMapper;
import com.mugsun.boot.system.mapper.SysUserRoleMapper;
import com.mugsun.boot.system.service.SysUserManageService;
import com.mugsun.boot.system.service.UserDataScopeGuard;
import com.mugsun.boot.system.service.UserRoleAssignGuard;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.io.ByteArrayInputStream;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 用户导出防 OOM 与公式注入守卫测试：
 * 1. 超出导出上限必须直接拒绝，严禁调用无界 selectListByQuery；
 * 2. 正常导出必须分页流式写出，并对 =/+/-/@ 开头单元格做公式注入中和。
 */
class SysUserExportGuardTest {

	private SysUserController newController(SysUserMapper userMapper) {
		return new SysUserController(
			userMapper,
			mock(PasswordEncoder.class),
			mock(AuditService.class),
			mock(SysUserRoleMapper.class),
			mock(SysRoleMapper.class),
			mock(SysDeptMapper.class),
			mock(SysPostMapper.class),
			mock(SecurityPolicyService.class),
			mock(NotifySendApi.class),
			mock(LoginLockService.class),
			mock(UsualLogService.class),
			mock(SysUserManageService.class),
			mock(UserRoleAssignGuard.class),
			mock(UserDataScopeGuard.class)
		);
	}

	@Test
	void exportRejectsWhenMatchingRowsExceedMaxLimitWithoutUnboundedQuery() {
		SysUserMapper userMapper = mock(SysUserMapper.class);
		when(userMapper.selectCountByQuery(any(QueryWrapper.class))).thenReturn(50_001L);

		SysUserController controller = newController(userMapper);
		MockHttpServletResponse response = new MockHttpServletResponse();

		assertThatThrownBy(() -> controller.export(response, null, null, null, null, null))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("50000");
		verify(userMapper, never()).selectListByQuery(any(QueryWrapper.class));
	}

	@Test
	void exportStreamsByPageAndNeutralizesFormulaInjection() {
		SysUserMapper userMapper = mock(SysUserMapper.class);
		when(userMapper.selectCountByQuery(any(QueryWrapper.class))).thenReturn(1L);

		SysUser evil = new SysUser();
		evil.setId(100L);
		evil.setUsername("=CMD|' /C calc'!A0");
		evil.setNickname("\tleadingTab");
		evil.setEmail("@evil.com");
		evil.setStatus(1);
		Page<SysUser> page1 = new Page<>(List.of(evil), 1, 200, 1);
		when(userMapper.paginate(anyLong(), anyLong(), anyLong(), any(QueryWrapper.class))).thenReturn(page1);

		SysUserController controller = newController(userMapper);
		MockHttpServletResponse response = new MockHttpServletResponse();
		controller.export(response, null, null, null, null, null);

		verify(userMapper, never()).selectListByQuery(any(QueryWrapper.class));
		org.mockito.ArgumentCaptor<QueryWrapper> countQw = org.mockito.ArgumentCaptor.forClass(QueryWrapper.class);
		verify(userMapper).selectCountByQuery(countQw.capture());
		assertThat(countQw.getValue().toSQL().toUpperCase())
			.as("COUNT(*) 查询严禁带 ORDER BY，否则 PostgreSQL 会直接 500 报 GROUP BY 错误")
			.doesNotContain("ORDER BY");
		verify(userMapper).paginate(anyLong(), anyLong(), org.mockito.ArgumentMatchers.eq(1L), any(QueryWrapper.class));
		assertThat(response.getHeader("Content-Disposition")).contains("filename*=UTF-8''");

		List<SysUserExportExcel> parsed = FastExcel.read(new ByteArrayInputStream(response.getContentAsByteArray()))
			.head(SysUserExportExcel.class).sheet().doReadSync();
		assertThat(parsed).hasSize(1);
		assertThat(parsed.get(0).getUsername()).startsWith("'=");
		assertThat(parsed.get(0).getNickname()).startsWith("'\t");
		assertThat(parsed.get(0).getEmail()).startsWith("'@");
	}

	@Test
	void removeAndResetPasswordEnforceEmptyAndBatchLimit() {
		SysUserController controller = newController(mock(SysUserMapper.class));
		List<Long> tooMany = java.util.stream.LongStream.rangeClosed(1, 201).boxed().toList();

		assertThatThrownBy(() -> controller.remove(tooMany))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("200");
		assertThatThrownBy(() -> controller.resetPassword(null))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("请先选择要重置密码的用户");
		assertThatThrownBy(() -> controller.resetPassword(List.of()))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("请先选择要重置密码的用户");
		assertThatThrownBy(() -> controller.resetPassword(tooMany))
			.isInstanceOf(ServiceException.class)
			.hasMessageContaining("200");
	}
}
