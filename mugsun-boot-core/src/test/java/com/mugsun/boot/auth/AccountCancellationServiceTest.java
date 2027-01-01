package com.mugsun.boot.auth;

import com.mugsun.boot.auth.spi.AuthAccount;
import com.mugsun.boot.auth.spi.AuthAccountPort;
import com.mugsun.boot.common.constant.ClientConstants;
import com.mugsun.boot.common.constant.RoleConstants;
import com.mugsun.boot.common.sms.SmsGateway;
import com.mugsun.boot.security.SecurityPolicyService;
import com.mugsun.boot.security.spi.PermissionLookupPort;
import com.mugsun.boot.system.service.SocialService;
import com.mugsun.boot.websocket.WsMessageSender;
import com.mugsun.core.tool.exception.ServiceException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PIPL 合规自助注销测试：
 * 超管保护、演示只读保护、二次确认校验、唯一索引匿名化释放、三方物理清理、全端 WS 断连 + kickout 与脱敏审计。
 */
class AccountCancellationServiceTest {

	private AccountDeleteProperties props;
	private AuthAccountPort accountPort;
	private PermissionLookupPort permissionLookupPort;
	private SocialService socialService;
	private PasswordEncoder passwordEncoder;
	private SecurityPolicyService securityPolicy;
	private AuthLoginService authLoginService;
	private SmsGateway smsService;
	private WsMessageSender wsMessageSender;
	private MockHttpServletRequest req;

	private long loginId = 88L;
	private List<String> activeTokens = List.of("tok-web-1", "tok-app-2");
	private final List<Long> kickedUsers = new ArrayList<>();

	@Test
	void closesByUserEvenWhenNoAccessRemains() {
		activeTokens = List.of();
		when(accountPort.findById(88L)).thenReturn(new AuthAccount(88L, "v1", "v1", null, null, null, 1, "s1", 0));
		when(accountPort.cancelAccount(eq(88L), anyString(), anyString())).thenReturn(true);
		createService(false).cancelCurrentUser("v1", null, null, "s1", req);
		verify(wsMessageSender).closeUser(88L, null, "账号已注销");
		assertThat(kickedUsers).containsExactly(88L);
	}

	private AccountCancellationService createService(boolean demoMode) {
		return createService(demoMode, null);
	}

	private AccountCancellationService createService(boolean demoMode, PlatformTransactionManager txManager) {
		return new AccountCancellationService(props, accountPort, permissionLookupPort, socialService,
			passwordEncoder, securityPolicy, authLoginService, smsService, wsMessageSender, demoMode, txManager) {
			@Override
			protected long currentLoginId() {
				return loginId;
			}

			@Override
			protected List<String> activeTokens(long userId) {
				return activeTokens;
			}

			@Override
			protected void kickoutAll(long userId) {
				kickedUsers.add(userId);
			}
		};
	}

	@BeforeEach
	void setUp() {
		props = new AccountDeleteProperties();
		props.setEnabled(true);
		props.setRequireVerify(false);

		accountPort = mock(AuthAccountPort.class);
		permissionLookupPort = mock(PermissionLookupPort.class);
		socialService = mock(SocialService.class);
		passwordEncoder = mock(PasswordEncoder.class);
		securityPolicy = mock(SecurityPolicyService.class);
		authLoginService = mock(AuthLoginService.class);
		smsService = mock(SmsGateway.class);
		wsMessageSender = mock(WsMessageSender.class);
		req = new MockHttpServletRequest("POST", "/app/auth/account/delete");
		req.setRemoteAddr("10.0.0.9");
		kickedUsers.clear();

		when(securityPolicy.generateOneTimePassword()).thenReturn("Mg1234-abcdefghij9a");
		when(passwordEncoder.encode(anyString())).thenReturn("{bcrypt}random-irreversible-hash");
		when(permissionLookupPort.findRoles(88L)).thenReturn(List.of(RoleConstants.USER));
	}

	@Test
	@DisplayName("演示环境与关闭开关时拒绝注销")
	void demoAndDisabledRejected() {
		assertThatThrownBy(() -> createService(true).cancelCurrentUser("测试", null, null, ClientConstants.APP_CLIENT_ID, req))
			.isInstanceOf(ServiceException.class).hasMessage("演示环境不允许注销账号");

		props.setEnabled(false);
		assertThatThrownBy(() -> createService(false).cancelCurrentUser("测试", null, null, ClientConstants.APP_CLIENT_ID, req))
			.isInstanceOf(ServiceException.class).hasMessageContaining("未开放自助注销");
	}

	@Test
	@DisplayName("超级管理员账号（用户名 admin 或持有 admin 角色）严禁自助注销")
	void adminAccountProtectedFromSelfDelete() {
		AuthAccount adminByName = new AuthAccount(1L, "admin", "超管", "h", "13800000000", null, 1, "000000", 0);
		loginId = 1L;
		when(accountPort.findById(1L)).thenReturn(adminByName);
		assertThatThrownBy(() -> createService(false).cancelCurrentUser("误点", null, null, ClientConstants.DEFAULT_CLIENT_ID, req))
			.isInstanceOf(ServiceException.class).hasMessageContaining("管理员账号不允许自助注销");

		AuthAccount adminByRole = new AuthAccount(2L, "ops_boss", "管理员", "h", "13800000001", null, 1, "000000", 0);
		loginId = 2L;
		when(accountPort.findById(2L)).thenReturn(adminByRole);
		when(permissionLookupPort.findRoles(2L)).thenReturn(List.of(RoleConstants.ADMIN));
		assertThatThrownBy(() -> createService(false).cancelCurrentUser("误点", null, null, ClientConstants.DEFAULT_CLIENT_ID, req))
			.isInstanceOf(ServiceException.class).hasMessageContaining("管理员账号不允许自助注销");

		verify(accountPort, never()).cancelAccount(any(), any(), any());
	}

	@Test
	@DisplayName("requireVerify=true 或传入凭证时强校验口令/短信验证码")
	void secondaryVerificationEnforced() {
		AuthAccount user = new AuthAccount(88L, "alice", "Alice", "{bcrypt}real", "13811112222", "a@b.com", 1, "000000", 0);
		when(accountPort.findById(88L)).thenReturn(user);

		props.setRequireVerify(true);
		assertThatThrownBy(() -> createService(false).cancelCurrentUser("不再使用", null, null, ClientConstants.APP_CLIENT_ID, req))
			.isInstanceOf(ServiceException.class).hasMessageContaining("完成身份确认");

		// 口令错误被拒
		when(authLoginService.decodePasswordNormalized("cipher-bad")).thenReturn("wrong");
		when(passwordEncoder.matches("wrong", "{bcrypt}real")).thenReturn(false);
		assertThatThrownBy(() -> createService(false).cancelCurrentUser("不再使用", "cipher-bad", null, ClientConstants.APP_CLIENT_ID, req))
			.isInstanceOf(ServiceException.class).hasMessageContaining("原密码错误");

		// 短信码错误或错用登录验证码均被拒（强制校验 PURPOSE_CANCEL）
		when(smsService.verifyCode("13811112222", "000000", SmsGateway.PURPOSE_CANCEL)).thenReturn(false);
		assertThatThrownBy(() -> createService(false).cancelCurrentUser("不再使用", null, "000000", ClientConstants.APP_CLIENT_ID, req))
			.isInstanceOf(ServiceException.class).hasMessageContaining("短信验证码错误");
		verify(smsService).verifyCode("13811112222", "000000", SmsGateway.PURPOSE_CANCEL);
		verify(smsService, never()).verifyCode("13811112222", "000000");
	}

	@Test
	@DisplayName("完整闭环：匿名化释放唯一索引 + 物理清理 OAuth + 全端 WS 断连与 kickout + 脱敏审计日志")
	void fullCancellationAnonymizesUnbindsKicksAndAudits() {
		AuthAccount user = new AuthAccount(88L, "alice", "Alice", "{bcrypt}real", "13811112222", "a@b.com", 1, "000000", 0);
		when(accountPort.findById(88L)).thenReturn(user);
		when(smsService.verifyCode("13811112222", "654321", SmsGateway.PURPOSE_CANCEL)).thenReturn(true);
		when(accountPort.cancelAccount(eq(88L), anyString(), eq("{bcrypt}random-irreversible-hash"))).thenReturn(true);

		String longReason = "不再使用\n".repeat(60);
		createService(false).cancelCurrentUser(longReason, null, "654321", ClientConstants.APP_CLIENT_ID, req);

		// 1) 验证匿名化用户名格式 del_<id>_<epoch> 且 ≤ 64 字符
		ArgumentCaptor<String> unameCaptor = ArgumentCaptor.forClass(String.class);
		verify(accountPort).cancelAccount(eq(88L), unameCaptor.capture(), eq("{bcrypt}random-irreversible-hash"));
		String anon = unameCaptor.getValue();
		assertThat(anon).startsWith("del_88_");
		assertThat(anon.length()).isLessThanOrEqualTo(64);

		// 2) 物理删除三方绑定
		verify(socialService).purgeAllOauthBindings(88L);

		// 3) 关闭全端 WebSocket 并全端 kickout
		verify(wsMessageSender).closeUser(88L, null, "账号已注销");
		verify(wsMessageSender).closeUser(88L, "tok-web-1", "账号已注销");
		verify(wsMessageSender).closeUser(88L, "tok-app-2", "账号已注销");
		assertThat(kickedUsers).containsExactly(88L);

		// 4) 审计日志记录匿名用户名、截断后的原因，不含明文手机号
		ArgumentCaptor<String> msgCaptor = ArgumentCaptor.forClass(String.class);
		verify(authLoginService).saveLoginLog(eq(anon), eq(req), eq(ClientConstants.APP_CLIENT_ID),
			eq("000000"), eq(1), msgCaptor.capture(), eq("account_delete"));
		assertThat(msgCaptor.getValue()).startsWith("账号自助注销：").doesNotContain("13811112222", "\n");
		assertThat(msgCaptor.getValue().length()).isLessThanOrEqualTo("账号自助注销：".length() + 200);
	}

	@Test
	@DisplayName("DB 事务提交失败时绝不误踢在线用户；提交成功后才按顺序断 WS / kickout / 写审计")
	void terminateSessionsRunsStrictlyAfterTxCommit() {
		AuthAccount user = new AuthAccount(88L, "alice", "Alice", "{bcrypt}real", "13811112222", "a@b.com", 1, "000000", 0);
		when(accountPort.findById(88L)).thenReturn(user);
		when(accountPort.cancelAccount(eq(88L), anyString(), anyString())).thenReturn(true);

		// 1) commit 失败 → 绝不调用 WS 断连、kickout 与审计日志
		PlatformTransactionManager failingTx = mock(PlatformTransactionManager.class);
		when(failingTx.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
		doThrow(new TransactionSystemException("db-commit-failed")).when(failingTx).commit(any());

		assertThatThrownBy(() -> createService(false, failingTx)
			.cancelCurrentUser("测试", null, null, ClientConstants.APP_CLIENT_ID, req))
			.isInstanceOf(TransactionSystemException.class);
		verify(wsMessageSender, never()).closeUser(any(), any(), any());
		assertThat(kickedUsers).isEmpty();
		verify(authLoginService, never()).saveLoginLog(any(), any(), any(), any(), eq(1), any(), any());

		// 2) commit 成功 → 严格按 cancelAccount → purgeAllOauthBindings → commit → closeUser → saveLoginLog 顺序执行
		PlatformTransactionManager okTx = mock(PlatformTransactionManager.class);
		SimpleTransactionStatus okStatus = new SimpleTransactionStatus();
		when(okTx.getTransaction(any())).thenReturn(okStatus);

		createService(false, okTx).cancelCurrentUser("测试", null, null, ClientConstants.APP_CLIENT_ID, req);
		InOrder order = inOrder(accountPort, socialService, okTx, wsMessageSender, authLoginService);
		order.verify(accountPort).cancelAccount(eq(88L), anyString(), anyString());
		order.verify(socialService).purgeAllOauthBindings(88L);
		order.verify(okTx).commit(okStatus);
		order.verify(wsMessageSender).closeUser(88L, null, "账号已注销");
		verify(wsMessageSender).closeUser(88L, "tok-web-1", "账号已注销");
		order.verify(authLoginService).saveLoginLog(anyString(), eq(req), eq(ClientConstants.APP_CLIENT_ID),
			eq("000000"), eq(1), anyString(), eq("account_delete"));
		assertThat(kickedUsers).containsExactly(88L);
	}
}
