package com.mugsun.boot.app;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.app.dto.AppLoginDTO;
import com.mugsun.boot.app.dto.AppUserVO;
import com.mugsun.boot.auth.AccountCancellationService;
import com.mugsun.boot.auth.AuthLoginService;
import com.mugsun.boot.auth.AuthTokenSessionService;
import com.mugsun.boot.auth.spi.AuthAccount;
import com.mugsun.boot.auth.spi.AuthAccountPort;
import com.mugsun.boot.captcha.CaptchaGate;
import com.mugsun.boot.client.ClientService;
import com.mugsun.boot.client.spi.ClientPolicy;
import com.mugsun.boot.common.constant.ClientConstants;
import com.mugsun.boot.common.crypto.GmCryptoConfig;
import com.mugsun.boot.common.crypto.Sm2Util;
import com.mugsun.boot.common.sms.SmsGateway;
import com.mugsun.boot.common.web.ClientIpResolver;
import com.mugsun.boot.security.EndpointSecurityPolicies;
import com.mugsun.boot.social.WechatMiniAppAuthService;
import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.exception.ServiceException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.Map;

/**
 * App 认证：滑块 ticket + SM2 密码 / 短信验证码 / 微信小程序一键登录 / PIPL 自助注销；不接受 PC 端 captchaToken。
 */
@RestController
@RequestMapping("/app/auth")
public class AppAuthController {

	private static final int SMS_COOLDOWN_SEC = 60;

	private final AppSliderCaptchaService sliderCaptchaService;
	private final AuthLoginService authLoginService;
	private final ClientService clientService;
	private final GmCryptoConfig gmCryptoConfig;
	private final AppUserReader userReader;
	private final AuthTokenSessionService authTokenSessionService;
	private final CaptchaGate captchaGate;
	private final SmsGateway smsService;
	private final WechatMiniAppAuthService wechatMiniAppAuthService;
	private final AccountCancellationService accountCancellationService;
	private final AuthAccountPort authAccountPort;

	public AppAuthController(AppSliderCaptchaService sliderCaptchaService, AuthLoginService authLoginService,
							 ClientService clientService, GmCryptoConfig gmCryptoConfig,
							 AppUserReader userReader,
							 AuthTokenSessionService authTokenSessionService,
							 CaptchaGate captchaGate, SmsGateway smsService,
							 WechatMiniAppAuthService wechatMiniAppAuthService,
							 AccountCancellationService accountCancellationService,
							 AuthAccountPort authAccountPort) {
		this.sliderCaptchaService = sliderCaptchaService;
		this.authLoginService = authLoginService;
		this.clientService = clientService;
		this.gmCryptoConfig = gmCryptoConfig;
		this.userReader = userReader;
		this.authTokenSessionService = authTokenSessionService;
		this.captchaGate = captchaGate;
		this.smsService = smsService;
		this.wechatMiniAppAuthService = wechatMiniAppAuthService;
		this.accountCancellationService = accountCancellationService;
		this.authAccountPort = authAccountPort;
	}

	@GetMapping("/sm2-public-key")
	public R<Map<String, Object>> sm2PublicKey() {
		Map<String, Object> data = new HashMap<>();
		data.put("gmEnabled", gmCryptoConfig.isGmEnabled());
		data.put("publicKey", gmCryptoConfig.isGmEnabled() ? Sm2Util.publicKey() : null);
		return R.data(data);
	}

	@PostMapping("/login")
	public R<Map<String, Object>> login(@RequestBody AppLoginDTO dto, HttpServletRequest request) {
		if (captchaGate.isEnabled()) {
			sliderCaptchaService.consumeTicket(dto == null ? null : dto.ticket(),
				EndpointSecurityPolicies.captchaScene("/app/auth/login"),
				ClientIpResolver.clientIp(request), request.getHeader("User-Agent"));
		}
		ClientPolicy client = clientService.loadClient(ClientConstants.APP_CLIENT_ID);
		return R.data(authLoginService.loginByPassword(
			dto == null ? null : dto.username(),
			dto == null ? null : dto.password(),
			dto == null ? null : dto.tenantId(),
			client, request));
	}

	/**
	 * App 专属发短信验证码：支持 {@code purpose=login}（默认，公开 + 五层防轰炸 + app-sms 滑块 ticket）
	 * 与 {@code purpose=cancel}（强制已登录，仅向当前账号绑定手机号发独立注销验证码）；非法 purpose 拒绝。
	 */
	@PostMapping("/sms-code")
	public R<Map<String, Object>> smsCode(@RequestBody(required = false) Map<String, String> body,
										  HttpServletRequest request) {
		if (EndpointSecurityPolicies.isCancelSms(body)) {
			return sendCancelSmsCode(body, request);
		}
		String rawPhone = body == null ? null : body.get("phone");
		String phone = SmsGateway.normalizePhone(rawPhone);
		if (phone == null) {
			throw new ServiceException("手机号不能为空。请填上手机号后再获取验证码或登录");
		}
		String ticket = body == null ? null : body.get("ticket");
		if (ticket == null || ticket.isBlank()) {
			ticket = body == null ? null : body.get("captchaToken");
		}
		// ⓪ 单 IP 每分钟短窗口（含无 ticket 请求）
		captchaGate.hitSmsBurstIp(request);
		// ① 只读查配额（超额不消耗用户 ticket）
		captchaGate.checkSmsQuota(phone, request);
		// ② 若行为验证码启用，原子核销 app-sms 专属 ticket（严格与 app-login 隔离）
		if (captchaGate.isEnabled()) {
			sliderCaptchaService.consumeTicket(ticket, EndpointSecurityPolicies.captchaScene("/app/auth/sms-code"),
				ClientIpResolver.clientIp(request), request.getHeader("User-Agent"));
		}
		// ③ 手机号短窗口（仅 ticket 核销成功后计数，防锁受害号码）
		captchaGate.hitSmsBurstPhone(phone);
		// ④ 原子配额计数 + 真实发送 + 失败审计
		captchaGate.takeSmsQuota(phone, request);
		try {
			smsService.sendCode(phone);
		} catch (RuntimeException e) {
			captchaGate.smsSendFailed(phone, request, e);
			throw e;
		}
		Map<String, Object> resp = new HashMap<>();
		resp.put("cooldownSec", SMS_COOLDOWN_SEC);
		if (smsService.isShowCode()) {
			resp.put("code", smsService.peekCode(phone));
		}
		return R.data(resp);
	}

	private R<Map<String, Object>> sendCancelSmsCode(Map<String, String> body, HttpServletRequest request) {
		long userId = currentLoginId();
		AuthAccount user = authAccountPort.findById(userId);
		if (user == null) {
			throw new ServiceException("账号不存在或已注销");
		}
		String boundPhone = SmsGateway.normalizePhone(user.phone());
		if (boundPhone == null) {
			throw new ServiceException("当前账号未绑定手机号，请改用密码确认注销");
		}
		String rawPhone = body == null ? null : body.get("phone");
		if (rawPhone != null && !rawPhone.isBlank()) {
			String supplied = SmsGateway.normalizePhone(rawPhone);
			if (!boundPhone.equals(supplied)) {
				throw new ServiceException("只能向当前账号绑定的手机号发送注销验证码");
			}
		}
		captchaGate.hitSmsBurstIp(request);
		captchaGate.checkSmsQuota(boundPhone, request);
		captchaGate.hitSmsBurstPhone(boundPhone);
		captchaGate.takeSmsQuota(boundPhone, request);
		try {
			smsService.sendCode(boundPhone, SmsGateway.PURPOSE_CANCEL);
		} catch (RuntimeException e) {
			captchaGate.smsSendFailed(boundPhone, request, e);
			throw e;
		}
		Map<String, Object> resp = new HashMap<>();
		resp.put("cooldownSec", SMS_COOLDOWN_SEC);
		if (smsService.isShowCode()) {
			resp.put("code", smsService.peekCode(boundPhone, SmsGateway.PURPOSE_CANCEL));
		}
		return R.data(resp);
	}

	protected long currentLoginId() {
		StpUtil.checkLogin();
		return StpUtil.getLoginIdAsLong();
	}

	/** App 专属短信验证码登录：走 APP_CLIENT_ID ClientPolicy、锁号、防枚举话术与 2FA 统一收口 */
	@PostMapping("/sms-login")
	public R<Map<String, Object>> smsLogin(@RequestBody(required = false) Map<String, String> body,
										   HttpServletRequest request) {
		ClientPolicy client = clientService.loadClient(ClientConstants.APP_CLIENT_ID);
		return R.data(authLoginService.loginBySms(
			body == null ? null : body.get("phone"),
			body == null ? null : body.get("code"),
			body == null ? null : body.get("tenantId"),
			client, request, smsService));
	}

	/** 微信小程序一键登录：支持纯微信登录与 getPhoneNumber 手机号快捷登录 */
	@PostMapping("/wechat-miniapp")
	public R<Map<String, Object>> wechatMiniAppLogin(@RequestBody(required = false) Map<String, String> body,
													 HttpServletRequest request) {
		ClientPolicy client = clientService.loadClient(ClientConstants.APP_CLIENT_ID);
		return R.data(wechatMiniAppAuthService.login(
			body == null ? null : body.get("code"),
			body == null ? null : body.get("phoneCode"),
			body == null ? null : body.get("tenantId"),
			client, request));
	}

	@PostMapping("/two-factor")
	public R<Map<String, Object>> twoFactor(@RequestBody Map<String, String> body, HttpServletRequest request) {
		ClientPolicy client = clientService.loadClient(ClientConstants.APP_CLIENT_ID);
		return R.data(authLoginService.completeTwoFactor(
			body.get("twoFactorToken"), body.get("code"), client, request));
	}

	/** 刷新轮换（公开，靠 refreshToken 自身鉴权；与 PC 端点同口径） */
	@PostMapping("/refresh")
	public R<Map<String, Object>> refresh(@RequestBody(required = false) Map<String, String> body,
										  HttpServletRequest request) {
		String presented = body == null ? null : body.get("refreshToken");
		AuthTokenSessionService.TokenPair pair = authTokenSessionService.rotate(presented, request);
		Map<String, Object> data = new HashMap<>();
		data.put("token", pair.token());
		data.put("refreshToken", pair.refreshToken());
		data.put("expiresIn", pair.expiresIn());
		return R.data(data);
	}

	@PostMapping("/logout")
	public R<Void> logout(@RequestBody(required = false) Map<String, String> body) {
		String refreshToken = body == null ? null : body.get("refreshToken");
		if (refreshToken != null && !refreshToken.isBlank()) {
			authTokenSessionService.revokeByRefresh(refreshToken);
		}
		if (StpUtil.isLogin()) {
			authLoginService.logout();
		}
		return R.success("已登出");
	}

	/** PIPL 合规自助注销：仅注销当前登录本人，事务性不可逆匿名化并踢出全端会话 */
	@PostMapping("/account/delete")
	@SaCheckLogin
	public R<Void> deleteAccount(@RequestBody(required = false) Map<String, String> body,
								 HttpServletRequest request) {
		accountCancellationService.cancelCurrentUser(
			body == null ? null : body.get("reason"),
			body == null ? null : body.get("password"),
			body == null ? null : body.get("smsCode"),
			ClientConstants.APP_CLIENT_ID, request);
		return R.success("账号已注销");
	}

	@GetMapping("/me")
	@SaCheckLogin
	public R<AppUserVO> me() {
		return R.data(userReader.me());
	}
}
