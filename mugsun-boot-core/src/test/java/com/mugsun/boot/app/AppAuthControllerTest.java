package com.mugsun.boot.app;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.app.dto.AppLoginDTO;
import com.mugsun.boot.auth.AccountCancellationService;
import com.mugsun.boot.auth.AuthLoginService;
import com.mugsun.boot.auth.AuthTokenSessionService;
import com.mugsun.boot.auth.spi.AuthAccountPort;
import com.mugsun.boot.captcha.CaptchaGate;
import com.mugsun.boot.client.ClientService;
import com.mugsun.boot.common.crypto.GmCryptoConfig;
import com.mugsun.boot.common.sms.SmsGateway;
import com.mugsun.boot.security.ForceChangePasswordInterceptor;
import com.mugsun.boot.security.LoginAuthInterceptor;
import com.mugsun.boot.security.spi.PasswordPolicyPort;
import com.mugsun.boot.tenant.TenantGuardInterceptor;
import com.mugsun.boot.tenant.TenantValidator;
import com.mugsun.boot.social.WechatMiniAppAuthService;
import com.mugsun.core.tool.exception.ServiceException;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AppAuthControllerTest {

	private final AppSliderCaptchaService slider = mock(AppSliderCaptchaService.class);
	private final CaptchaGate gate = mock(CaptchaGate.class);
	private final AuthLoginService login = mock(AuthLoginService.class);
	private final AuthTokenSessionService sessions = mock(AuthTokenSessionService.class);
	private final AppAuthController controller = new AppAuthController(slider, login, mock(ClientService.class),
		mock(GmCryptoConfig.class), mock(AppUserReader.class), sessions, gate, mock(SmsGateway.class),
		mock(WechatMiniAppAuthService.class), mock(AccountCancellationService.class), mock(AuthAccountPort.class));

	@Test
	void loginSkipsDisabledSlider() {
		var request = new MockHttpServletRequest("POST", "/app/auth/login");
		when(gate.isEnabled()).thenReturn(false);
		assertThat(controller.login(new AppLoginDTO("u", "v1", null, "t1"), request).isSuccess()).isTrue();
		verifyNoInteractions(slider);
		verify(login).loginByPassword("u", "v1", "t1", null, request);
	}

	@Test
	void enabledSliderRejectsBadTicketBeforePasswordLogin() {
		var request = new MockHttpServletRequest("POST", "/app/auth/login");
		when(gate.isEnabled()).thenReturn(true);
		doThrow(new ServiceException("请完成滑动验证")).when(slider)
			.consumeTicket(eq("v1"), eq(AppSliderCaptchaService.SCENE_LOGIN), any(), any());
		assertThatThrownBy(() -> controller.login(new AppLoginDTO("u", "v1", "v1", "t1"), request))
			.isInstanceOf(ServiceException.class).hasMessage("请完成滑动验证");
		verifyNoInteractions(login);
	}

	@Test
	void refreshOnlyLogoutWorksThroughLoginGuard() throws Exception {
		var tenants = mock(TenantValidator.class);
		var mvc = MockMvcBuilders.standaloneSetup(controller)
			.addInterceptors(new LoginAuthInterceptor(), new ForceChangePasswordInterceptor(mock(PasswordPolicyPort.class)),
				new TenantGuardInterceptor(tenants)).build();
		try (var stp = mockStatic(StpUtil.class)) {
			stp.when(StpUtil::isLogin).thenReturn(false);
			mvc.perform(post("/app/auth/logout").header("Authorization", "tok-old").contentType(MediaType.APPLICATION_JSON)
					.content("{\"refreshToken\":\"tok-a\"}"))
				.andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200));
			stp.verify(StpUtil::checkLogin, never());
			verify(sessions).revokeByRefresh("tok-a");
			verifyNoInteractions(login, tenants);
		}
	}

	@Test
	void activeLogoutAlsoSupportsEmptyBody() throws Exception {
		var mvc = MockMvcBuilders.standaloneSetup(controller).build();
		try (var stp = mockStatic(StpUtil.class)) {
			stp.when(StpUtil::isLogin).thenReturn(true);
			mvc.perform(post("/app/auth/logout")).andExpect(status().isOk());
			verify(login).logout();
			verifyNoInteractions(sessions);
		}
	}
}
