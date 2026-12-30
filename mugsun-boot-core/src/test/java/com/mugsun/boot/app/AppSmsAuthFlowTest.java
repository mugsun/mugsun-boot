package com.mugsun.boot.app;

import com.mugsun.boot.app.dto.AppSliderCheckDTO;
import com.mugsun.boot.app.dto.AppSliderGenerateVO;
import com.mugsun.boot.app.dto.AppSliderTrackPoint;
import com.mugsun.boot.auth.AccountCancellationService;
import com.mugsun.boot.auth.AuthLoginService;
import com.mugsun.boot.auth.AuthTokenSessionService;
import com.mugsun.boot.auth.IpRegionService;
import com.mugsun.boot.auth.LoginLockService;
import com.mugsun.boot.auth.PlaintextPasswordTlsGate;
import com.mugsun.boot.auth.TwoFactorService;
import com.mugsun.boot.auth.spi.AuthAccount;
import com.mugsun.boot.auth.spi.AuthAccountPort;
import com.mugsun.boot.captcha.CaptchaAuditSink;
import com.mugsun.boot.captcha.CaptchaGate;
import com.mugsun.boot.captcha.CaptchaProperties;
import com.mugsun.boot.captcha.SliderCaptchaService;
import com.mugsun.boot.captcha.image.BackgroundLibrary;
import com.mugsun.boot.captcha.image.PuzzleRenderer;
import com.mugsun.boot.captcha.store.MemoryCaptchaStore;
import com.mugsun.boot.client.ClientService;
import com.mugsun.boot.client.spi.ClientPolicy;
import com.mugsun.boot.common.constant.ClientConstants;
import com.mugsun.boot.common.crypto.GmCryptoConfig;
import com.mugsun.boot.common.sms.SmsGateway;
import com.mugsun.boot.log.spi.LoginLogSink;
import com.mugsun.boot.security.SecurityPolicyService;
import com.mugsun.boot.social.WechatMiniAppAuthService;
import com.mugsun.boot.tenant.TenantValidator;
import com.mugsun.boot.websocket.WsMessageSender;
import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.exception.ServiceException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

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
 * 移动端短信验证码与登录闭环测试：
 * 1) AppSliderCaptchaService 场景隔离（app-login / app-sms 互不可串用，非法 scene 拒绝）；
 * 2) POST /app/auth/sms-code 五层防轰炸执行顺序与配额保护；
 * 3) POST /app/auth/sms-login 锁号、防枚举、租户/停用与 2FA 挑战。
 */
class AppSmsAuthFlowTest {

	private AtomicLong clock;
	private AppSliderCaptchaService sliderService;

	@BeforeEach
	void setUp() {
		clock = new AtomicLong(1_700_000_000_000L);
		CaptchaProperties props = new CaptchaProperties();
		props.getSlider().setBindIp(true);
		props.getSlider().setBindUa(true);
		MemoryCaptchaStore store = new MemoryCaptchaStore();
		PuzzleRenderer renderer = new PuzzleRenderer(props, new BackgroundLibrary(props));
		SliderCaptchaService engine = new SliderCaptchaService(store, props, renderer, mock(CaptchaAuditSink.class), clock::get);
		sliderService = new AppSliderCaptchaService(engine);
	}

	private String solveTicket(String scene, String ip, String ua) {
		AppSliderGenerateVO gen = sliderService.generate(scene, ip);
		int x = sliderService.peekExpectedX(gen.captchaId());
		long start = clock.get();
		clock.addAndGet(600);
		long end = clock.get();
		List<AppSliderTrackPoint> tracks = new ArrayList<>();
		for (int i = 0; i <= 10; i++) {
			int curX = (int) Math.round(x * (i / 10.0));
			tracks.add(new AppSliderTrackPoint(curX, (i % 2), i * 55L));
		}
		AppSliderCheckDTO dto = new AppSliderCheckDTO(gen.captchaId(), x, start, end, tracks);
		return sliderService.check(dto, ip, ua);
	}

	@Test
	@DisplayName("滑块场景隔离：app-login 与 app-sms ticket 严禁跨场景串用，非法 scene 直接拒绝")
	void sliderSceneIsolationAndRejectInvalidScene() {
		assertThatThrownBy(() -> sliderService.generate("sms", "1.2.3.4"))
			.isInstanceOf(ServiceException.class).hasMessageContaining("不支持的验证码场景");
		assertThatThrownBy(() -> sliderService.generate("evil", "1.2.3.4"))
			.isInstanceOf(ServiceException.class).hasMessageContaining("不支持的验证码场景");

		// app-login ticket 不可用于 app-sms（且验证失败即消费销毁）
		String loginTicket = solveTicket(null, "1.2.3.4", "AppUA/1.0");
		assertThatThrownBy(() -> sliderService.consumeTicket(loginTicket, AppSliderCaptchaService.SCENE_SMS, "1.2.3.4", "AppUA/1.0"))
			.isInstanceOf(ServiceException.class).hasMessageContaining("请完成滑动验证");

		// app-sms ticket 不可用于 app-login
		String smsTicket = solveTicket(AppSliderCaptchaService.SCENE_SMS, "1.2.3.4", "AppUA/1.0");
		assertThatThrownBy(() -> sliderService.consumeTicket(smsTicket, "1.2.3.4", "AppUA/1.0"))
			.isInstanceOf(ServiceException.class).hasMessageContaining("请完成滑动验证");

		// 正确场景一次性消费成功，重放被拒
		String validSmsTicket = solveTicket(AppSliderCaptchaService.SCENE_SMS, "1.2.3.4", "AppUA/1.0");
		sliderService.consumeTicket(validSmsTicket, AppSliderCaptchaService.SCENE_SMS, "1.2.3.4", "AppUA/1.0");
		assertThatThrownBy(() -> sliderService.consumeTicket(validSmsTicket, AppSliderCaptchaService.SCENE_SMS, "1.2.3.4", "AppUA/1.0"))
			.isInstanceOf(ServiceException.class).hasMessageContaining("请完成滑动验证");
	}

	@Test
	@DisplayName("/app/auth/sms-code 严格按五层防轰炸顺序执行并返回 cooldownSec=60")
	void smsCodeEnforcesFiveLayerOrder() {
		AppSliderCaptchaService mockSlider = mock(AppSliderCaptchaService.class);
		CaptchaGate captchaGate = mock(CaptchaGate.class);
		SmsGateway smsService = mock(SmsGateway.class);
		when(captchaGate.isEnabled()).thenReturn(true);
		when(smsService.isShowCode()).thenReturn(true);
		when(smsService.peekCode("13800138000")).thenReturn("654321");

		AppAuthController controller = new AppAuthController(
			mockSlider, mock(AuthLoginService.class), mock(ClientService.class), mock(GmCryptoConfig.class),
			mock(AppUserReader.class), mock(AuthTokenSessionService.class), captchaGate, smsService,
			mock(WechatMiniAppAuthService.class), mock(AccountCancellationService.class), mock(AuthAccountPort.class));

		MockHttpServletRequest req = new MockHttpServletRequest("POST", "/app/auth/sms-code");
		req.setRemoteAddr("10.1.2.3");
		req.addHeader("User-Agent", "MugsunApp/1.0");

		R<Map<String, Object>> resp = controller.smsCode(
			Map.of("phone", "+86 13800138000", "ticket", "t-123"), req);

		assertThat(resp.isSuccess()).isTrue();
		assertThat(resp.getData()).containsEntry("cooldownSec", 60).containsEntry("code", "654321");

		InOrder order = inOrder(captchaGate, mockSlider, smsService);
		order.verify(captchaGate).hitSmsBurstIp(req);
		order.verify(captchaGate).checkSmsQuota("13800138000", req);
		order.verify(mockSlider).consumeTicket("t-123", AppSliderCaptchaService.SCENE_SMS, "10.1.2.3", "MugsunApp/1.0");
		order.verify(captchaGate).hitSmsBurstPhone("13800138000");
		order.verify(captchaGate).takeSmsQuota("13800138000", req);
		order.verify(smsService).sendCode("13800138000");
	}

	@Test
	@DisplayName("/app/auth/sms-code 配额已满时不消耗用户 ticket，发送失败记录审计")
	void smsCodeQuotaFailurePreservesTicketAndSendFailureAudits() {
		AppSliderCaptchaService mockSlider = mock(AppSliderCaptchaService.class);
		CaptchaGate captchaGate = mock(CaptchaGate.class);
		SmsGateway smsService = mock(SmsGateway.class);
		when(captchaGate.isEnabled()).thenReturn(true);

		AppAuthController controller = new AppAuthController(
			mockSlider, mock(AuthLoginService.class), mock(ClientService.class), mock(GmCryptoConfig.class),
			mock(AppUserReader.class), mock(AuthTokenSessionService.class), captchaGate, smsService,
			mock(WechatMiniAppAuthService.class), mock(AccountCancellationService.class), mock(AuthAccountPort.class));

		MockHttpServletRequest req = new MockHttpServletRequest("POST", "/app/auth/sms-code");
		doThrow(new ServiceException("配额超限")).when(captchaGate).checkSmsQuota("13800138000", req);

		assertThatThrownBy(() -> controller.smsCode(Map.of("phone", "13800138000", "captchaToken", "tok-1"), req))
			.isInstanceOf(ServiceException.class).hasMessage("配额超限");
		verify(mockSlider, never()).consumeTicket(any(), any(), any(), any());

		// 恢复配额，验证发送异常走 smsSendFailed 审计
		Mockito.reset(captchaGate, mockSlider, smsService);
		when(captchaGate.isEnabled()).thenReturn(true);
		doThrow(new ServiceException("短信通道异常")).when(smsService).sendCode("13800138000");

		assertThatThrownBy(() -> controller.smsCode(Map.of("phone", "13800138000", "captchaToken", "tok-2"), req))
			.isInstanceOf(ServiceException.class).hasMessage("短信通道异常");
		verify(mockSlider).consumeTicket(eq("tok-2"), eq(AppSliderCaptchaService.SCENE_SMS), anyString(), any());
		verify(captchaGate).smsSendFailed(eq("13800138000"), eq(req), any(ServiceException.class));
	}

	@Test
	@DisplayName("/app/auth/sms-code purpose=cancel 仅向当前登录账号绑定手机发独立注销验证码，拒绝他人手机号与非法 purpose")
	void smsCodeCancelPurposeEnforcesSelfBoundPhoneAndRejectsInvalidPurpose() {
		AppSliderCaptchaService mockSlider = mock(AppSliderCaptchaService.class);
		CaptchaGate captchaGate = mock(CaptchaGate.class);
		SmsGateway smsService = mock(SmsGateway.class);
		AuthAccountPort accountPort = mock(AuthAccountPort.class);
		when(captchaGate.isEnabled()).thenReturn(true);
		when(smsService.isShowCode()).thenReturn(true);
		when(smsService.peekCode("13800138000", SmsGateway.PURPOSE_CANCEL)).thenReturn("998877");
		when(accountPort.findById(42L)).thenReturn(
			new AuthAccount(42L, "alice", "Alice", "hash", "+86 13800138000", null, 1, "000000", 0));

		AppAuthController controller = new AppAuthController(
			mockSlider, mock(AuthLoginService.class), mock(ClientService.class), mock(GmCryptoConfig.class),
			mock(AppUserReader.class), mock(AuthTokenSessionService.class), captchaGate, smsService,
			mock(WechatMiniAppAuthService.class), mock(AccountCancellationService.class), accountPort) {
			@Override
			protected long currentLoginId() {
				return 42L;
			}
		};

		MockHttpServletRequest req = new MockHttpServletRequest("POST", "/app/auth/sms-code");
		assertThatThrownBy(() -> controller.smsCode(Map.of("purpose", "reset", "phone", "13800138000"), req))
			.isInstanceOf(ServiceException.class).hasMessage("不支持的短信验证码用途");
		assertThatThrownBy(() -> controller.smsCode(Map.of("purpose", "cancel", "phone", "13900000000"), req))
			.isInstanceOf(ServiceException.class).hasMessage("只能向当前账号绑定的手机号发送注销验证码");

		R<Map<String, Object>> resp = controller.smsCode(Map.of("purpose", "cancel"), req);
		assertThat(resp.isSuccess()).isTrue();
		assertThat(resp.getData()).containsEntry("cooldownSec", 60).containsEntry("code", "998877");
		verify(mockSlider, never()).consumeTicket(any(), any(), any(), any());
		verify(smsService).sendCode("13800138000", SmsGateway.PURPOSE_CANCEL);
		verify(smsService, never()).sendCode("13800138000");
	}

	@Test
	@DisplayName("/app/auth/sms-login 支持防枚举、锁号与 2FA 二次挑战")
	void smsLoginSupportsLockAntiEnumAndTwoFactor() {
		AuthAccountPort accountPort = mock(AuthAccountPort.class);
		LoginLockService lockService = mock(LoginLockService.class);
		LoginLogSink logSink = mock(LoginLogSink.class);
		TwoFactorService twoFactor = mock(TwoFactorService.class);
		SecurityPolicyService policy = mock(SecurityPolicyService.class);
		TenantValidator tenantValidator = mock(TenantValidator.class);
		SmsGateway smsService = mock(SmsGateway.class);

		AuthLoginService loginService = new AuthLoginService(
			accountPort, mock(PasswordEncoder.class), lockService, logSink, twoFactor, policy,
			tenantValidator, mock(GmCryptoConfig.class), mock(WsMessageSender.class),
			mock(IpRegionService.class), mock(PlaintextPasswordTlsGate.class), mock(AuthTokenSessionService.class));

		ClientPolicy appClient = new ClientPolicy(ClientConstants.APP_CLIENT_ID, 1, 3, 86400, 1);
		MockHttpServletRequest req = new MockHttpServletRequest("POST", "/app/auth/sms-login");
		when(lockService.keyOf("phone", "13800138000")).thenReturn("phone:13800138000");

		// 1) 验证码错误 → 统一防枚举话术 + 记录失败
		when(smsService.verifyCode("13800138000", "000000")).thenReturn(false);
		assertThatThrownBy(() -> loginService.loginBySms("13800138000", "000000", "000000", appClient, req, smsService))
			.isInstanceOf(ServiceException.class).hasMessageContaining("手机号或验证码错误");
		verify(lockService).recordFail("phone:13800138000");

		// 2) 验证码对但手机号未注册 → 同样返回统一防枚举话术
		when(smsService.verifyCode("13800138000", "123456")).thenReturn(true);
		when(accountPort.findByTenantAndPhone("000000", "13800138000")).thenReturn(null);
		assertThatThrownBy(() -> loginService.loginBySms("13800138000", "123456", "000000", appClient, req, smsService))
			.isInstanceOf(ServiceException.class).hasMessageContaining("手机号或验证码错误");

		// 3) 命中账号且 2FA 开启 → 下发二次挑战
		AuthAccount user = new AuthAccount(42L, "alice", "Alice", "hash", "13800138000", "a@test.com", 1, "000000", 0);
		when(accountPort.findByTenantAndPhone("000000", "13800138000")).thenReturn(user);
		when(tenantValidator.validate("000000")).thenReturn(null);
		when(twoFactor.isRequiredForUser(42L)).thenReturn(true);
		when(policy.getTwoFactorChannel()).thenReturn("sms");
		when(twoFactor.challenge(42L, "13800138000")).thenReturn(new String[]{"2fa-tok-9", "888999"});

		Map<String, Object> result = loginService.loginBySms("13800138000", "123456", "000000", appClient, req, smsService);
		assertThat(result)
			.containsEntry("twoFactorRequired", true)
			.containsEntry("twoFactorToken", "2fa-tok-9")
			.containsEntry("twoFactorCode", "888999");
		verify(lockService).clear("phone:13800138000");
	}
}
