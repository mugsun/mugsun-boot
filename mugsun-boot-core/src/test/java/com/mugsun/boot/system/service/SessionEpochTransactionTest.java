package com.mugsun.boot.system.service;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.auth.AuthTokenListener;
import com.mugsun.boot.auth.AuthController;
import com.mugsun.boot.auth.AuthLoginService;
import com.mugsun.boot.auth.spi.AuthAccount;
import com.mugsun.boot.security.SecurityPolicyService;
import com.mugsun.boot.system.controller.SysUserController;
import com.mugsun.boot.system.entity.SysUser;
import com.mugsun.boot.system.mapper.SysUserRoleMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import com.mugsun.boot.auth.AuthTokenSessionService;
import com.mugsun.boot.auth.spi.AuthAccountPort.SessionEpochAdvanced;
import com.mugsun.boot.common.tx.JdbcTransactionFixture;
import com.mugsun.boot.system.mapper.SysUserMapper;
import com.mugsun.boot.websocket.WsMessageSender;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class SessionEpochTransactionTest {
	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void passwordControllersRollbackVersionWithoutEvictingSessions(boolean selfService) throws Exception {
		try (var db = new JdbcTransactionFixture(); var stp = mockStatic(StpUtil.class)) {
			db.jdbc.execute("create table sys_user (" + JdbcTransactionFixture.AUDIT
				+ ", session_epoch bigint not null default 1)");
			db.jdbc.execute("insert into sys_user(id) values(7)");
			var mapper = db.mapper(SysUserMapper.class);
			var port = spy(new LocalAuthAccountPort(mapper, null, null, null));
			var events = mock(org.springframework.context.ApplicationEventPublisher.class);
			var permissions = mock(LocalPermissionLookupPort.class);
			port.setEvents(events);
			port.setPermissionCache(permissions);
			doReturn(new AuthAccount(7L, "v1", null, "v1", null, null, 1, "s1", 0)).when(port).findById(7L);
			doNothing().when(port).updatePassword(eq(7L), anyString(), eq(0));
			var policy = mock(SecurityPolicyService.class);
			var login = mock(AuthLoginService.class);
			var encoder = mock(PasswordEncoder.class);
			when(encoder.matches(any(), eq("v1"))).thenReturn(true);
			when(encoder.encode(any())).thenReturn("s1");
			when(login.decodePassword(anyString())).thenReturn("v1");
			when(policy.generateOneTimePassword()).thenReturn("s1");
			stp.when(StpUtil::getLoginIdAsLong).thenReturn(7L);
			var personal = new AuthController(port, encoder, null, login, policy, null, null, null, null, null,
				null, null, null, null, null, null, null, null, null, null);
			var users = mock(SysUserMapper.class);
			when(users.selectOneById(7L)).thenReturn(new SysUser());
			var admin = new SysUserController(users, encoder, null, mock(SysUserRoleMapper.class),
				null, null, null, policy, null, null, null, null, null, mock(UserDataScopeGuard.class));
			ReflectionTestUtils.setField(admin, "authAccountPort", port);
			db.tx.executeWithoutResult(tx -> {
				if (selfService) {
					db.transactional(personal).updatePassword(new AuthController.UpdatePasswordDTO("v1", "s1"));
				} else {
					db.transactional(admin).resetPassword(List.of(7L));
				}
				assertThat(mapper.sessionEpoch(7L)).isEqualTo(2);
				tx.setRollbackOnly();
			});
			assertThat(mapper.sessionEpoch(7L)).isOne();
			verifyNoInteractions(events, permissions);
			stp.verify(() -> StpUtil.kickout(any()), never());
		}
	}

	@Test
	void rollbackKeepsEpochTerminalPermissionsAndSocketThenCommitAdvancesOnce() throws Exception {
		try (var db = new JdbcTransactionFixture(); var stp = mockStatic(StpUtil.class)) {
			db.jdbc.execute("create table sys_user (" + JdbcTransactionFixture.AUDIT
				+ ", session_epoch bigint not null default 1)");
			db.jdbc.execute("insert into sys_user(id) values(7)");
			var mapper = db.mapper(SysUserMapper.class);
			var sessions = mock(AuthTokenSessionService.class);
			var ws = mock(WsMessageSender.class);
			var permissions = mock(LocalPermissionLookupPort.class);
			var listener = new AuthTokenListener(sessions, ws);
			var port = new LocalAuthAccountPort(mapper, null, null, null);
			port.setEvents(event -> listener.onEpochAdvanced((SessionEpochAdvanced) event));
			port.setPermissionCache(permissions);
			db.tx.executeWithoutResult(tx -> {
				port.invalidateSessions(7L);
				assertThat(mapper.sessionEpoch(7L)).isEqualTo(2);
				tx.setRollbackOnly();
			});
			assertThat(mapper.sessionEpoch(7L)).isOne();
			stp.verifyNoInteractions();
			verifyNoInteractions(sessions, permissions, ws);
			db.tx.executeWithoutResult(tx -> {
				port.invalidateSessions(7L);
				stp.verifyNoInteractions();
				verifyNoInteractions(sessions, permissions, ws);
			});
			assertThat(mapper.sessionEpoch(7L)).isEqualTo(2);
			stp.verify(() -> StpUtil.kickout(7L));
			verify(permissions).evictUser(7L);
			verify(ws).closeUser(eq(7L), isNull(), anyString());
		}
	}
}
