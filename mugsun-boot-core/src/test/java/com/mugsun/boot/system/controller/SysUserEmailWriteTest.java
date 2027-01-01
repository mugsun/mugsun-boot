package com.mugsun.boot.system.controller;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.common.constant.FieldMaskConstants;
import com.mugsun.boot.common.tx.JdbcTransactionFixture;
import com.mugsun.boot.log.AuditService;
import com.mugsun.boot.security.SecurityPolicyService;
import com.mugsun.boot.system.entity.SysUser;
import com.mugsun.boot.system.excel.SysUserExcel;
import com.mugsun.boot.system.mapper.SysUserMapper;
import com.mugsun.boot.system.mapper.SysUserRoleMapper;
import com.mugsun.boot.system.service.SysUserManageService;
import com.mugsun.boot.system.service.UserDataScopeGuard;
import com.mugsun.boot.system.service.UserRoleAssignGuard;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class SysUserEmailWriteTest {
	@ParameterizedTest
	@CsvSource({
		"true, u*@example.test,",
		"true, u***@example.test,",
		"false, u***@example.test,",
		"true, *,",
		"false, v1@example.test,",
		"true, v1@example.test, v1@example.test"
	})
	void submitAndBothImportModesShareEmailWriteRules(boolean allowed, String email, String expected) {
		var users = mock(SysUserMapper.class);
		var service = mock(SysUserManageService.class);
		var controller = new SysUserController(users, mock(PasswordEncoder.class), null,
			mock(SysUserRoleMapper.class), null, null, null, mock(SecurityPolicyService.class),
			null, null, null, service, mock(UserRoleAssignGuard.class), mock(UserDataScopeGuard.class));
		try (var stp = mockStatic(StpUtil.class)) {
			stp.when(() -> StpUtil.hasPermission(FieldMaskConstants.PERM_USER_EMAIL_PLAIN)).thenReturn(allowed);
			var user = new SysUser();
			user.setUsername("v1");
			user.setEmail(email);
			controller.submit(user);
			verify(service).create(same(user), isNull());
			assertThat(user.getEmail()).isEqualTo(expected);

			var existing = new SysUser();
			existing.setId(7L);
			when(users.selectOneById(7L)).thenReturn(existing);
			var patch = new SysUser();
			patch.setId(7L);
			patch.setEmail(email);
			controller.submit(patch);
			verify(service).update(same(patch), same(existing), isNull());
			assertThat(patch.getEmail()).isEqualTo(expected);

			when(users.selectOneByQuery(any())).thenReturn(null, existing);
			var row = new SysUserExcel();
			row.setEmail(email);
			ReflectionTestUtils.invokeMethod(controller, "importRow", row, "v1", true, "s1", null);
			ReflectionTestUtils.invokeMethod(controller, "importRow", row, "v1", true, "s1", null);
			var written = ArgumentCaptor.forClass(SysUser.class);
			verify(service).importCreate(written.capture(), eq("s1"), isNull());
			verify(service).importOverwrite(written.capture(), isNull());
			assertThat(written.getAllValues()).extracting(SysUser::getEmail).containsExactly(expected, expected);
		}
	}

	@ParameterizedTest
	@CsvSource({
		"true, u***@example.test, v1@example.test",
		"true, u*@example.test, v1@example.test",
		"false, u***@example.test, v1@example.test",
		"false, v2@example.test, v1@example.test",
		"true, v2@example.test, v2@example.test"
	})
	void submitAndExcelOverwritePersistOnlyAuthorizedPlainEmail(boolean allowed, String email, String expected)
			throws Exception {
		try (var db = new JdbcTransactionFixture(); var stp = mockStatic(StpUtil.class)) {
			db.jdbc.execute("create table sys_user (" + JdbcTransactionFixture.AUDIT + """
				, username varchar, password varchar, nickname varchar, real_name varchar, sex int,
				birthday date, avatar varchar, code varchar, leader_id bigint, is_leader int, status int,
				dept_id bigint, post_id bigint, tenant_id varchar, email varchar, phone varchar, id_card varchar,
				id_card_hash varchar, id_card_bidx varchar, phone_hash varchar, phone_bidx varchar,
				must_change_password int, session_epoch bigint default 1 not null)
				""");
			db.jdbc.update("insert into sys_user(id,username,email) values(7,'v1','v1@example.test')");
			var users = db.mapper(SysUserMapper.class);
			var roles = mock(SysUserRoleMapper.class);
			var scope = mock(UserDataScopeGuard.class);
			var service = db.transactional(new SysUserManageService(users, roles, null, null,
				mock(AuditService.class), null, null, null, scope));
			var controller = new SysUserController(users, null, null, roles, null, null, null, null,
				null, null, null, service, mock(UserRoleAssignGuard.class), scope);
			stp.when(() -> StpUtil.hasPermission(FieldMaskConstants.PERM_USER_EMAIL_PLAIN)).thenReturn(allowed);
			var patch = new SysUser();
			patch.setId(7L);
			patch.setNickname("s1");
			patch.setEmail(email);
			controller.submit(patch);
			assertThat(db.jdbc.queryForObject("select email from sys_user where id=7 and nickname='s1'", String.class))
				.isEqualTo(expected);

			db.jdbc.update("update sys_user set email='v1@example.test' where id=7");
			var row = new SysUserExcel();
			row.setNickname("s2");
			row.setEmail(email);
			ReflectionTestUtils.invokeMethod(controller, "importRow", row, "v1", true, "s1", null);
			assertThat(db.jdbc.queryForObject("select email from sys_user where id=7 and nickname='s2'", String.class))
				.isEqualTo(expected);
		}
	}
}
