package com.mugsun.boot.auth;

import cn.dev33.satoken.session.SaSession;
import cn.dev33.satoken.session.SaTerminalInfo;
import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.auth.spi.AuthAccountPort;
import com.mugsun.boot.common.tx.JdbcTransactionFixture;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.boot.websocket.WsMessageSender;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.*;

class OnlineControllerTest {
	private final AuthAccountPort accounts = mock(AuthAccountPort.class);
	private final WsMessageSender ws = mock(WsMessageSender.class);
	private final OnlineController controller = new OnlineController(accounts, ws, null);

	private SaTerminalInfo terminal(String device, String token) {
		var terminal = mock(SaTerminalInfo.class);
		when(terminal.getDeviceType()).thenReturn(device);
		when(terminal.getTokenValue()).thenReturn(token);
		return terminal;
	}

	@Test
	void matchingTerminalIsRetiredAfterCommitWithoutAdvancingUserEpoch() throws Exception {
		try (var db = new JdbcTransactionFixture(); var tenant = mockStatic(TenantContext.class);
			 var stp = mockStatic(StpUtil.class)) {
			var tokens = mock(AuthTokenSessionService.class);
			var listener = new AuthTokenListener(tokens, ws);
			var session = mock(SaSession.class);
			var terminals = List.of(terminal("s1", "tok-a"), terminal("v1", "v1"));
			when(session.terminalListCopy()).thenReturn(terminals);
			stp.when(() -> StpUtil.getSessionByLoginId("7", false)).thenReturn(session);
			stp.when(() -> StpUtil.kickoutByTokenValue("tok-a")).thenAnswer(call -> {
				listener.doKickout("s1", 7L, "tok-a");
				return null;
			});
			var request = Map.of("loginId", "7", "deviceType", "s1", "tokenMask", "****");
			db.tx.executeWithoutResult(tx -> {
				controller.kickout(request);
				tx.setRollbackOnly();
			});
			stp.verify(() -> StpUtil.kickoutByTokenValue(anyString()), never());
			db.tx.executeWithoutResult(tx -> {
				controller.kickout(request);
				verifyNoInteractions(tokens, ws);
			});
			stp.verify(() -> StpUtil.kickoutByTokenValue("tok-a"));
			stp.verify(() -> StpUtil.kickoutByTokenValue("v1"), never());
			verify(tokens).revokeByAccessToken("tok-a");
			verify(ws).closeUser(isNull(), eq("tok-a"), anyString());
			verifyNoInteractions(accounts);
		}
	}

	@Test
	void missingOrAmbiguousTerminalDoesNotExpandToWholeAccount() {
		try (var tenant = mockStatic(TenantContext.class); var stp = mockStatic(StpUtil.class)) {
			var request = Map.of("loginId", "7", "deviceType", "s1");
			controller.kickout(request);
			var session = mock(SaSession.class);
			var terminals = List.of(terminal("s1", "tok-a"), terminal("s1", "v1"));
			when(session.terminalListCopy()).thenReturn(terminals);
			stp.when(() -> StpUtil.getSessionByLoginId("7", false)).thenReturn(session);
			controller.kickout(request);
			controller.kickout(Map.of("loginId", "7", "deviceType", "v1", "tokenMask", "****"));
			stp.verify(() -> StpUtil.kickoutByTokenValue(anyString()), never());
			verifyNoInteractions(accounts, ws);
		}
	}

	@Test
	void wholeAccountRequestAdvancesEpochWithoutRequiringALiveTerminal() {
		try (var tenant = mockStatic(TenantContext.class); var stp = mockStatic(StpUtil.class)) {
			controller.kickout(Map.of("loginId", "7"));
			verify(accounts).invalidateSessions(7L);
			stp.verifyNoInteractions();
		}
	}
}
