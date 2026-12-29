package com.mugsun.boot.social;

import com.mugsun.boot.auth.AuthLoginService;
import com.mugsun.boot.auth.spi.AuthAccount;
import com.mugsun.boot.auth.spi.AuthAccountPort;
import com.mugsun.boot.client.spi.ClientPolicy;
import com.mugsun.boot.common.constant.ClientConstants;
import com.mugsun.boot.security.SecurityPolicyService;
import com.mugsun.boot.system.entity.SysUserOauth;
import com.mugsun.boot.system.service.SocialService;
import com.mugsun.boot.tenant.TenantValidator;
import com.mugsun.core.tool.exception.ServiceException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 微信小程序登录绑定策略测试：
 * openid → unionid 跨端贯通 → 手机号匹配老用户防裂变 → 自动注册/拒绝 → 手机号安全回填 → IP 限流。
 */
class WechatMiniAppAuthServiceTest {

	private WechatMiniAppProperties props;
	private WechatMiniAppClient wechatClient;
	private SocialService socialService;
	private AuthAccountPort accountPort;
	private PasswordEncoder passwordEncoder;
	private SecurityPolicyService securityPolicy;
	private TenantValidator tenantValidator;
	private AuthLoginService authLoginService;
	private WechatMiniAppAuthService service;
	private ClientPolicy appClient;
	private MockHttpServletRequest req;

	@BeforeEach
	void setUp() {
		props = new WechatMiniAppProperties();
		props.setEnabled(true);
		props.setAppId("wx_app");
		props.setAppSecret("wx_sec");
		props.setAutoRegister(true);
		props.setRequirePhone(false);
		props.setIpRateLimitPerMinute(10);

		wechatClient = mock(WechatMiniAppClient.class);
		socialService = mock(SocialService.class);
		accountPort = mock(AuthAccountPort.class);
		passwordEncoder = mock(PasswordEncoder.class);
		securityPolicy = mock(SecurityPolicyService.class);
		tenantValidator = mock(TenantValidator.class);
		authLoginService = mock(AuthLoginService.class);

		when(tenantValidator.validate(anyString())).thenReturn(null);
		when(securityPolicy.generateOneTimePassword()).thenReturn("Mg1234-abcdefghij9a");
		when(securityPolicy.getRegisterRoleCode()).thenReturn("user");
		when(passwordEncoder.encode(anyString())).thenReturn("{bcrypt}encoded");

		service = new WechatMiniAppAuthService(props, wechatClient, socialService, accountPort,
			passwordEncoder, securityPolicy, tenantValidator, authLoginService,
			(org.springframework.data.redis.core.StringRedisTemplate) null);
		appClient = new ClientPolicy(ClientConstants.APP_CLIENT_ID, 1, 3, 86400, 1);
		req = new MockHttpServletRequest("POST", "/app/auth/wechat-miniapp");
		req.setRemoteAddr("10.0.0.1");
	}

	@Test
	@DisplayName("未启用或强制手机号缺失时直接拒绝")
	void disabledOrMissingRequiredPhoneRejected() {
		props.setEnabled(false);
		assertThatThrownBy(() -> service.login("c1", null, null, appClient, req))
			.isInstanceOf(ServiceException.class).hasMessage("微信小程序登录未启用");

		props.setEnabled(true);
		props.setRequirePhone(true);
		assertThatThrownBy(() -> service.login("c1", null, null, appClient, req))
			.isInstanceOf(ServiceException.class).hasMessageContaining("请先授权手机号");
	}

	@Test
	@DisplayName("unionId 跨端命中已有微信用户时自动补建 wechat_miniapp 映射，不重复注册")
	void unionIdLinksAcrossAppsWithoutDuplicateUser() {
		when(wechatClient.code2Session("c1")).thenReturn(new WechatMiniAppClient.MiniAppSession("open-ma", "union-777"));
		SysUserOauth otherAppBind = new SysUserOauth();
		otherAppBind.setUserId(101L);
		otherAppBind.setSource("wechat_open");
		otherAppBind.setOpenId("open-pc");
		otherAppBind.setUnionId("union-777");
		when(socialService.findOauthBinding(WechatMiniAppAuthService.SOURCE, "open-ma")).thenReturn(null);
		when(socialService.findOauthByUnionId("union-777")).thenReturn(otherAppBind);

		AuthAccount existing = new AuthAccount(101L, "pc_user", "老用户", "pwd", "13800001111", null, 1, "000000", 0);
		when(accountPort.findById(101L)).thenReturn(existing);
		when(authLoginService.completeLoginWithTwoFactor(eq(existing), eq(appClient), eq(req),
			eq(WechatMiniAppAuthService.SOURCE), anyString())).thenReturn(Map.of("token", "tok-101"));

		Map<String, Object> resp = service.login("c1", null, "000000", appClient, req);

		assertThat(resp).containsEntry("token", "tok-101");
		verify(socialService).insertOauthBinding(101L, WechatMiniAppAuthService.SOURCE, "open-ma", "union-777");
		verify(accountPort, never()).registerUserWithRole(any(), any(), any(), any(), any(), any());
	}

	@Test
	@DisplayName("openid/unionid 未命中但手机号命中平台老用户时自动绑定，杜绝同号裂变双账号")
	void phoneMatchesExistingUserAndBindsWithoutAutoRegister() {
		when(wechatClient.code2Session("c2")).thenReturn(new WechatMiniAppClient.MiniAppSession("open-new", null));
		when(wechatClient.getPhoneNumber("pc-2")).thenReturn("13900002222");
		when(socialService.findOauthBinding(WechatMiniAppAuthService.SOURCE, "open-new")).thenReturn(null);

		AuthAccount existing = new AuthAccount(202L, "old_phone_user", "老王", "pwd", "13900002222", null, 1, "000000", 0);
		when(accountPort.findByTenantAndPhone("000000", "13900002222")).thenReturn(existing);
		when(authLoginService.completeLoginWithTwoFactor(eq(existing), eq(appClient), eq(req),
			eq(WechatMiniAppAuthService.SOURCE), anyString())).thenReturn(Map.of("token", "tok-202"));

		Map<String, Object> resp = service.login("c2", "pc-2", "000000", appClient, req);

		assertThat(resp).containsEntry("token", "tok-202");
		verify(socialService).insertOauthBinding(202L, WechatMiniAppAuthService.SOURCE, "open-new", null);
		verify(accountPort, never()).registerUserWithRole(any(), any(), any(), any(), any(), any());
	}

	@Test
	@DisplayName("已绑定老用户无手机号时安全回填，已有不同手机号时绝不覆盖防劫持")
	void existingUserPhoneBackfillOnlyWhenEmpty() {
		SysUserOauth bind = new SysUserOauth();
		bind.setUserId(303L);
		bind.setSource(WechatMiniAppAuthService.SOURCE);
		bind.setOpenId("open-303");

		when(wechatClient.code2Session("c3")).thenReturn(new WechatMiniAppClient.MiniAppSession("open-303", null));
		when(wechatClient.getPhoneNumber("pc-3")).thenReturn("13700003333");
		when(socialService.findOauthBinding(WechatMiniAppAuthService.SOURCE, "open-303")).thenReturn(bind);

		AuthAccount noPhone = new AuthAccount(303L, "u303", "无号", "pwd", null, null, 1, "000000", 0);
		AuthAccount withPhone = new AuthAccount(303L, "u303", "无号", "pwd", "13700003333", null, 1, "000000", 0);
		when(accountPort.findById(303L)).thenReturn(noPhone, withPhone);
		when(accountPort.bindPhoneIfEmpty(303L, "13700003333")).thenReturn(true);
		when(authLoginService.completeLoginWithTwoFactor(eq(withPhone), eq(appClient), eq(req),
			eq(WechatMiniAppAuthService.SOURCE), anyString())).thenReturn(Map.of("token", "tok-303"));

		service.login("c3", "pc-3", "000000", appClient, req);
		verify(accountPort).bindPhoneIfEmpty(303L, "13700003333");

		// 已有不同手机号时不调用 bindPhoneIfEmpty
		AuthAccount otherPhone = new AuthAccount(404L, "u404", "有号", "pwd", "13600004444", null, 1, "000000", 0);
		bind.setUserId(404L);
		when(accountPort.findById(404L)).thenReturn(otherPhone);
		when(authLoginService.completeLoginWithTwoFactor(eq(otherPhone), eq(appClient), eq(req),
			eq(WechatMiniAppAuthService.SOURCE), anyString())).thenReturn(Map.of("token", "tok-404"));

		service.login("c3", "pc-3", "000000", appClient, req);
		verify(accountPort, never()).bindPhoneIfEmpty(eq(404L), anyString());
	}

	@Test
	@DisplayName("全未命中时按 autoRegister 自动建 wxma_ 账号并绑定，autoRegister=false 拒绝")
	void autoRegisterCreatesUserAndDisabledAutoRegisterRejects() {
		when(wechatClient.code2Session("c4")).thenReturn(new WechatMiniAppClient.MiniAppSession("open-fresh", "u-fresh"));
		when(wechatClient.getPhoneNumber("pc-4")).thenReturn("13500005555");
		when(socialService.findOauthBinding(WechatMiniAppAuthService.SOURCE, "open-fresh")).thenReturn(null);
		when(socialService.findOauthByUnionId("u-fresh")).thenReturn(null);
		when(accountPort.findByTenantAndPhone("000000", "13500005555")).thenReturn(null);
		when(accountPort.registerUserWithRole(eq("000000"), anyString(), anyString(), eq("{bcrypt}encoded"),
			eq("13500005555"), eq("user"))).thenReturn(505L);
		AuthAccount created = new AuthAccount(505L, "wxma_abcdef123456", "微信用户123456", "{bcrypt}encoded",
			"13500005555", null, 1, "000000", 0);
		when(accountPort.findById(505L)).thenReturn(created);
		when(authLoginService.completeLoginWithTwoFactor(eq(created), eq(appClient), eq(req),
			eq(WechatMiniAppAuthService.SOURCE), anyString())).thenReturn(Map.of("token", "tok-505"));

		Map<String, Object> resp = service.login("c4", "pc-4", "000000", appClient, req);
		assertThat(resp).containsEntry("token", "tok-505");
		verify(socialService).insertOauthBinding(505L, WechatMiniAppAuthService.SOURCE, "open-fresh", "u-fresh");

		props.setAutoRegister(false);
		assertThatThrownBy(() -> service.login("c4", "pc-4", "000000", appClient, req))
			.isInstanceOf(ServiceException.class).hasMessageContaining("尚未绑定平台用户");
	}

	@Test
	@DisplayName("单 IP 短窗口防刷限流在调用微信接口前拦下")
	void ipRateLimitBlocksBeforeCallingWechatApi() {
		props.setIpRateLimitPerMinute(2);
		when(wechatClient.code2Session(anyString())).thenThrow(new ServiceException("mock-stop"));
		for (int i = 0; i < 2; i++) {
			assertThatThrownBy(() -> service.login("c", null, null, appClient, req)).hasMessage("mock-stop");
		}
		assertThatThrownBy(() -> service.login("c", null, null, appClient, req))
			.isInstanceOf(ServiceException.class).hasMessage("请求过于频繁，请稍后再试");
	}

	@Test
	@DisplayName("并发双击首次登录撞唯一索引：TransactionTemplate 回滚避免孤儿用户，并回查绑定幂等成功")
	void concurrentRegistrationRollsBackAndRecoversIdempotently() {
		PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
		SimpleTransactionStatus txStatus = new SimpleTransactionStatus();
		when(txManager.getTransaction(any())).thenReturn(txStatus);

		WechatMiniAppAuthService txService = new WechatMiniAppAuthService(props, wechatClient, socialService, accountPort,
			passwordEncoder, securityPolicy, tenantValidator, authLoginService, null, txManager);

		SysUserOauth winnerBind = new SysUserOauth();
		winnerBind.setUserId(606L);
		winnerBind.setSource(WechatMiniAppAuthService.SOURCE);
		winnerBind.setOpenId("open-race");

		AuthAccount draftUser = new AuthAccount(607L, "wxma_loser", "微信用户", "{bcrypt}encoded", null, null, 1, "000000", 0);
		AuthAccount winnerUser = new AuthAccount(606L, "wxma_winner", "微信用户", "{bcrypt}encoded", null, null, 1, "000000", 0);

		when(wechatClient.code2Session("c-race")).thenReturn(new WechatMiniAppClient.MiniAppSession("open-race", null));
		when(socialService.findOauthBinding(WechatMiniAppAuthService.SOURCE, "open-race")).thenReturn(null, winnerBind);
		when(accountPort.registerUserWithRole(eq("000000"), anyString(), anyString(), eq("{bcrypt}encoded"),
			eq(null), eq("user"))).thenReturn(607L);
		when(accountPort.findById(607L)).thenReturn(draftUser);
		when(accountPort.findById(606L)).thenReturn(winnerUser);
		doThrow(new DuplicateKeyException("uk_user_oauth_source_openid"))
			.when(socialService).insertOauthBinding(607L, WechatMiniAppAuthService.SOURCE, "open-race", null);
		when(authLoginService.completeLoginWithTwoFactor(eq(winnerUser), eq(appClient), eq(req),
			eq(WechatMiniAppAuthService.SOURCE), anyString())).thenReturn(Map.of("token", "tok-606"));

		Map<String, Object> resp = txService.login("c-race", null, "000000", appClient, req);

		assertThat(resp).containsEntry("token", "tok-606");
		verify(txManager).rollback(txStatus);
		verify(txManager, never()).commit(any());
	}

	@Test
	@DisplayName("显式指定租户与已绑定用户租户不一致时直接拒绝（覆盖 openId 与 unionId 两条路径）")
	void explicitCrossTenantRejectedForOpenIdAndUnionId() {
		SysUserOauth bind = new SysUserOauth();
		bind.setUserId(701L);
		bind.setSource(WechatMiniAppAuthService.SOURCE);
		bind.setOpenId("open-t0");
		AuthAccount tenant0User = new AuthAccount(701L, "u701", "租户0用户", "pwd", null, null, 1, "000000", 0);

		when(wechatClient.code2Session("c-cross-1")).thenReturn(new WechatMiniAppClient.MiniAppSession("open-t0", "u-t0"));
		when(socialService.findOauthBinding(WechatMiniAppAuthService.SOURCE, "open-t0")).thenReturn(bind);
		when(accountPort.findById(701L)).thenReturn(tenant0User);

		assertThatThrownBy(() -> service.login("c-cross-1", null, "100001", appClient, req))
			.isInstanceOf(ServiceException.class).hasMessageContaining("不属于当前租户");
		verify(socialService, never()).fillOauthUnionIdIfEmpty(any(), any());

		// unionId 跨端路径同样拦截跨租户串号
		SysUserOauth crossBind = new SysUserOauth();
		crossBind.setUserId(701L);
		crossBind.setSource("wechat_open");
		crossBind.setUnionId("u-cross");
		when(wechatClient.code2Session("c-cross-2")).thenReturn(new WechatMiniAppClient.MiniAppSession("open-new-t1", "u-cross"));
		when(socialService.findOauthBinding(WechatMiniAppAuthService.SOURCE, "open-new-t1")).thenReturn(null);
		when(socialService.findOauthByUnionId("u-cross")).thenReturn(crossBind);

		assertThatThrownBy(() -> service.login("c-cross-2", null, "100001", appClient, req))
			.isInstanceOf(ServiceException.class).hasMessageContaining("不属于当前租户");
		verify(socialService, never()).insertOauthBinding(eq(701L), any(), any(), any());
	}

	@Test
	@DisplayName("历史孤儿 sys_user_oauth 绑定（用户已不存在）自动物理清理并完成新绑定自愈")
	void orphanBindingPurgedAndSelfHealed() {
		SysUserOauth orphan = new SysUserOauth();
		orphan.setUserId(999L);
		orphan.setSource(WechatMiniAppAuthService.SOURCE);
		orphan.setOpenId("open-orphan");

		when(wechatClient.code2Session("c-orphan")).thenReturn(new WechatMiniAppClient.MiniAppSession("open-orphan", null));
		when(socialService.findOauthBinding(WechatMiniAppAuthService.SOURCE, "open-orphan")).thenReturn(orphan);
		when(accountPort.findById(999L)).thenReturn(null);
		when(accountPort.registerUserWithRole(eq("000000"), anyString(), anyString(), eq("{bcrypt}encoded"),
			eq(null), eq("user"))).thenReturn(808L);
		AuthAccount fresh = new AuthAccount(808L, "wxma_healed", "微信用户", "{bcrypt}encoded", null, null, 1, "000000", 0);
		when(accountPort.findById(808L)).thenReturn(fresh);
		when(authLoginService.completeLoginWithTwoFactor(eq(fresh), eq(appClient), eq(req),
			eq(WechatMiniAppAuthService.SOURCE), anyString())).thenReturn(Map.of("token", "tok-808"));

		Map<String, Object> resp = service.login("c-orphan", null, "000000", appClient, req);

		assertThat(resp).containsEntry("token", "tok-808");
		verify(socialService).purgeOauthBinding(WechatMiniAppAuthService.SOURCE, "open-orphan");
		verify(socialService).insertOauthBinding(808L, WechatMiniAppAuthService.SOURCE, "open-orphan", null);
	}
}
