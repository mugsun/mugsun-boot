package com.mugsun.boot.system;

import cn.idev.excel.FastExcel;
import com.mugsun.boot.auth.LoginLockService;
import com.mugsun.boot.common.constant.FieldMaskConstants;
import com.mugsun.boot.common.mask.FieldMaskContext;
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
import com.mugsun.core.excel.ExcelUtil;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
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
	void spreadsheetUsesImmutablePermissionsCapturedBeforeLazyPageRead() {
		String phone = "1".repeat(11);
		SysUser user = new SysUser();
		user.setId(1L);
		user.setUsername("u");
		user.setPhone(phone);
		var mapper = mock(SysUserMapper.class);
		var permissions = new ArrayList<String>();
		when(mapper.selectCountByQuery(any(QueryWrapper.class))).thenReturn(1L);
		when(mapper.paginate(anyLong(), anyLong(), anyLong(), any(QueryWrapper.class)))
			.thenAnswer(call -> {
				// 分页时模拟越权替换或原权限列表和线程上下文同时被清空。
				if (permissions.isEmpty()) {
					FieldMaskContext.resolve(List.of("*"));
				} else {
					permissions.clear();
					FieldMaskContext.clear();
				}
				return new Page<>(List.of(user), 1, 200, 1);
			});
		var controller = newController(mapper);
		try {
			assertThat(exportedPhone(controller)).isNullOrEmpty();
			permissions.add(FieldMaskConstants.PERM_USER_PHONE);
			FieldMaskContext.resolve(permissions);
			assertThat(exportedPhone(controller)).isEqualTo("111****1111");
			permissions.add("*");
			FieldMaskContext.resolve(permissions);
			assertThat(exportedPhone(controller)).isEqualTo(phone);
			assertThat(user.getPhone()).isEqualTo(phone);
		} finally {
			FieldMaskContext.clear();
		}
	}

	@Test
	void deferredIterationKeepsTheAuditModeFromExportStart() {
		var user = new SysUser();
		user.setId(1L);
		user.setPhone("1".repeat(11));
		user.setEmail("user@example.test");
		var mapper = mock(SysUserMapper.class);
		when(mapper.selectCountByQuery(any(QueryWrapper.class))).thenReturn(1L);
		when(mapper.paginate(anyLong(), anyLong(), anyLong(), any(QueryWrapper.class)))
			.thenReturn(new Page<>(List.of(user), 1, 200, 1));
		var controller = newController(mapper);
		org.mockito.ArgumentCaptor<Iterable<SysUserExportExcel>> rows = org.mockito.ArgumentCaptor.captor();
		try (var excel = mockStatic(ExcelUtil.class)) {
			FieldMaskContext.resolve(List.of("*"));
			var response = new MockHttpServletResponse();
			FieldMaskContext.maskedRead(() -> {
				controller.export(response, null, null, null, null, null);
				return null;
			});
			excel.verify(() -> ExcelUtil.write(any(java.io.OutputStream.class), org.mockito.ArgumentMatchers.eq("用户"),
				rows.capture(), org.mockito.ArgumentMatchers.eq(SysUserExportExcel.class)));
			assertThat(FieldMaskContext.isMaskOnly()).isFalse();
			var row = rows.getValue().iterator().next();
			assertThat(row.getPhone()).isEqualTo("111****1111");
			assertThat(row.getEmail()).isEqualTo("u***@example.test");
			assertThat(user.getEmail()).isEqualTo("user@example.test");
		} finally {
			FieldMaskContext.clear();
		}
	}

	private String exportedPhone(SysUserController controller) {
		var response = new MockHttpServletResponse();
		controller.export(response, null, null, null, null, null);
		List<SysUserExportExcel> rows = FastExcel.read(new ByteArrayInputStream(response.getContentAsByteArray()))
			.head(SysUserExportExcel.class).sheet().doReadSync();
		return rows.getFirst().getPhone();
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
		try {
			FieldMaskContext.resolve(List.of("*"));
			controller.export(response, null, null, null, null, null);
		} finally {
			FieldMaskContext.clear();
		}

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
