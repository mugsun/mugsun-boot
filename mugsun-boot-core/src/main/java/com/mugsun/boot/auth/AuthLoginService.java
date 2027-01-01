package com.mugsun.boot.auth;

import com.mugsun.boot.common.mask.ContactMask;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.auth.spi.AuthAccount;
import com.mugsun.boot.auth.spi.AuthAccountPort;
import com.mugsun.boot.client.spi.ClientPolicy;
import com.mugsun.boot.common.constant.AuthConstants;
import com.mugsun.boot.common.constant.MonitorConstants;
import com.mugsun.boot.common.constant.TenantConstants;
import com.mugsun.boot.common.web.ClientIpResolver;
import com.mugsun.boot.log.spi.LoginLogEntry;
import com.mugsun.boot.log.spi.LoginLogSink;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.boot.websocket.WsMessageSender;
import com.mugsun.core.tool.exception.ServiceException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

/**
 * 登录内核：账号口令校验、锁号、租户闸门、双因子、发 token。
 * PC {@code /auth/login} 与 App {@code /app/auth/login} 共用，通道只负责各自人机校验。
 */
@Service
public class AuthLoginService {

	private static final Logger log = LoggerFactory.getLogger(AuthLoginService.class);

	private final AuthAccountPort authAccountPort;
	private final PasswordEncoder passwordEncoder;
	private final LoginLockService loginLockService;
	private final LoginLogSink loginLogSink;
	private final TwoFactorService twoFactorService;
	private final com.mugsun.boot.security.SecurityPolicyService securityPolicyService;
	private final com.mugsun.boot.tenant.TenantValidator tenantValidator;
	private final com.mugsun.boot.common.crypto.GmCryptoConfig gmCryptoConfig;
	private final WsMessageSender wsMessageSender;
	private final IpRegionService ipRegionService;
	private final PlaintextPasswordTlsGate plaintextTlsGate;
	private final AuthTokenSessionService authTokenSessionService;

	public AuthLoginService(AuthAccountPort authAccountPort, PasswordEncoder passwordEncoder,
							LoginLockService loginLockService, LoginLogSink loginLogSink,
							TwoFactorService twoFactorService,
							com.mugsun.boot.security.SecurityPolicyService securityPolicyService,
							com.mugsun.boot.tenant.TenantValidator tenantValidator,
							com.mugsun.boot.common.crypto.GmCryptoConfig gmCryptoConfig,
							WsMessageSender wsMessageSender,
							IpRegionService ipRegionService,
							PlaintextPasswordTlsGate plaintextTlsGate,
							AuthTokenSessionService authTokenSessionService) {
		this.authTokenSessionService = authTokenSessionService;
		this.plaintextTlsGate = plaintextTlsGate;
		this.authAccountPort = authAccountPort;
		this.passwordEncoder = passwordEncoder;
		this.loginLockService = loginLockService;
		this.loginLogSink = loginLogSink;
		this.twoFactorService = twoFactorService;
		this.securityPolicyService = securityPolicyService;
		this.tenantValidator = tenantValidator;
		this.gmCryptoConfig = gmCryptoConfig;
		this.wsMessageSender = wsMessageSender;
		this.ipRegionService = ipRegionService;
	}

	/**
	 * 账号+SM2 密文密码登录（人机校验已在调用方完成）。
	 */
	public Map<String, Object> loginByPassword(String username, String passwordCipher, String tenantIdRaw,
												 ClientPolicy client, HttpServletRequest request) {
		if (username == null || username.isBlank()) {
			throw new ServiceException("账号或密码错误。请核对账号和密码后再登录");
		}
		String tenantId = (tenantIdRaw == null || tenantIdRaw.isBlank())
			? TenantConstants.DEFAULT_TENANT_ID : tenantIdRaw;
		String lockKey = loginLockService.keyForLogin(tenantId, username, com.mugsun.boot.common.web.ClientIpResolver.clientIp(request));
		loginLockService.assertNotLocked(lockKey);
		AuthAccount user = authAccountPort.findByTenantAndUsername(tenantId, username);
		String rawPassword;
		try {
			rawPassword = decodePassword(passwordCipher);
		} catch (PlaintextPasswordTlsGate.InsecureTransportException e) {
			throw e;
		} catch (Exception e) {
			rawPassword = null;
		}
		if (user == null || rawPassword == null || !passwordEncoder.matches(rawPassword, user.password())) {
			loginLockService.recordFail(lockKey);
			saveLoginLog(username, request, client.clientId(), tenantId, 0, "账号或密码错误。请核对账号和密码后再登录", "password");
			throw new ServiceException("账号或密码错误。请核对账号和密码后再登录");
		}
		String tenantInvalid = tenantValidator.validate(tenantId);
		if (tenantInvalid != null) {
			saveLoginLog(username, request, client.clientId(), tenantId, 0, tenantInvalid, "password");
			throw new ServiceException(tenantInvalid);
		}
		assertUserLoginable(user, username, request, client.clientId());
		loginLockService.clear(lockKey);
		upgradePasswordIfNeeded(user, rawPassword);
		return completeLoginWithTwoFactor(user, client, request, "password", "登录成功");
	}

	/**
	 * 短信验证码登录（App 端复用：走 ClientPolicy、失败锁定、防枚举话术、租户/停用校验与 2FA 挑战）。
	 */
	public Map<String, Object> loginBySms(String rawPhone, String code, String requestedTenant,
										  ClientPolicy client, HttpServletRequest request,
										  com.mugsun.boot.common.sms.SmsGateway smsService) {
		String phone = com.mugsun.boot.common.sms.SmsGateway.normalizePhone(rawPhone);
		if (phone == null) {
			throw new ServiceException("手机号不能为空。请填上手机号后再获取验证码或登录");
		}
		String lockKey = loginLockService.keyOf("phone", phone);
		loginLockService.assertNotLocked(lockKey);
		if (!smsService.verifyCode(phone, code)) {
			loginLockService.recordFail(lockKey);
			saveSmsFailure(phone, request, client.clientId(), "短信验证码错误");
			throw new ServiceException("手机号或验证码错误。请核对手机号和验证码后再登录");
		}
		AuthAccount user = requestedTenant != null && !requestedTenant.isBlank()
			? authAccountPort.findByTenantAndPhone(
				com.mugsun.boot.captcha.CaptchaGate.normalizeTenant(requestedTenant), phone)
			: authAccountPort.findLatestByPhone(phone);
		if (user == null) {
			loginLockService.recordFail(lockKey);
			saveSmsFailure(phone, request, client.clientId(), "手机号未注册");
			throw new ServiceException("手机号或验证码错误。请核对手机号和验证码后再登录");
		}
		String tenantInvalid = tenantValidator.validate(user.tenantId());
		if (tenantInvalid != null) {
			saveLoginLog(user.username(), request, client.clientId(), user.tenantId(), 0, tenantInvalid, "sms");
			throw new ServiceException(tenantInvalid);
		}
		assertUserLoginable(user, user.username(), request, client.clientId(), "sms");
		loginLockService.clear(lockKey);
		return completeLoginWithTwoFactor(user, client, request, "sms", "短信登录成功");
	}

	/** 统一登录收口：开启双因子时下发二次挑战，否则按 ClientPolicy 签发 token 并记登录日志 */
	public Map<String, Object> completeLoginWithTwoFactor(AuthAccount user, ClientPolicy client,
														  HttpServletRequest request,
														  String grantType, String logMsg) {
		if (twoFactorService.isRequiredForUser(user.id())) {
			String[] challenge = twoFactorService.challenge(user.id(), twoFactorContact(user));
			saveLoginLog(user.username(), request, client.clientId(), user.tenantId(), 1, "登录待二次验证", grantType);
			Map<String, Object> resp = new HashMap<>();
			resp.put("twoFactorRequired", true);
			resp.put("twoFactorToken", challenge[0]);
			if (challenge[1] != null) {
				resp.put("twoFactorCode", challenge[1]);
			}
			if (challenge.length > 2 && challenge[2] != null) {
				resp.put("twoFactorMethod", challenge[2]);
			}
			return resp;
		}
		return issueToken(user, client, request, logMsg, grantType);
	}

	/** 历史 BCrypt 口令验密成功后透明升级为 Argon2id（保留原 mustChangePassword 标记，升级异常不阻断本次登录） */
	public void upgradePasswordIfNeeded(AuthAccount user, String rawPassword) {
		if (user == null || user.id() == null || rawPassword == null || user.password() == null) {
			return;
		}
		if (!passwordEncoder.upgradeEncoding(user.password())) {
			return;
		}
		try {
			String upgraded = passwordEncoder.encode(rawPassword);
			int mustChange = user.mustChangePassword() == null ? 0 : user.mustChangePassword();
			authAccountPort.updatePassword(user.id(), upgraded, mustChange);
		} catch (Exception e) {
			log.warn("登录口令透明升级至 Argon2id 失败（不影响本次登录） userId={}", user.id(), e);
		}
	}

	/** 双因子二次校验通过后发 token */
	public Map<String, Object> completeTwoFactor(String twoFactorToken, String code, ClientPolicy client,
												 HttpServletRequest request) {
		Long userId = twoFactorService.verify(twoFactorToken, code);
		AuthAccount user = requireUsableMfaAccount(userId, request, client.clientId());
		return issueToken(user, client, request, "双因子登录成功", "password");
	}

	private AuthAccount requireUsableMfaAccount(Long userId, HttpServletRequest request, String clientId) {
		AuthAccount user = userId == null ? null : authAccountPort.findById(userId);
		if (user == null || !userId.equals(user.id()) || user.tenantId() == null || user.tenantId().isBlank()) {
			throw new ServiceException(AuthTokenSessionService.EXPIRED_MESSAGE);
		}
		assertUserLoginable(user, user.username(), request, clientId);
		// 挑战期间可能跨节点停用租户，不复用发起挑战时的可用性快照。
		tenantValidator.evict(user.tenantId());
		String invalid = tenantValidator.validate(user.tenantId());
		if (invalid != null) {
			saveLoginLog(user.username(), request, clientId, user.tenantId(), 0, invalid, "password");
			throw new ServiceException(invalid);
		}
		return user;
	}

	/**
	 * 发会话收口（不写日志，文案由各通道自理）：短时效 access + refresh 双令牌。
	 * access 有效期在签发处统一钳制（见 {@link AuthTokenSessionService#clampAccessTimeout}），空闲活跃超时显式写入。
	 */
	public Map<String, Object> issueSession(AuthAccount user, ClientPolicy client, HttpServletRequest request) {
		String ip = ClientIpResolver.clientIp(request);
		long accessTimeout = AuthTokenSessionService.clampAccessTimeout(client.tokenTimeout());
		StpUtil.login(user.id(), new cn.dev33.satoken.stp.parameter.SaLoginParameter()
			.setDeviceType(client.clientId())
			.setTimeout(accessTimeout)
			.setActiveTimeout(AuthTokenSessionService.ACTIVE_TIMEOUT_SECONDS)
			.setTerminalExtra(MonitorConstants.TERMINAL_EXTRA_IP, ip)
			.setTerminalExtra(MonitorConstants.TERMINAL_EXTRA_UA, truncateUa(request)));
		StpUtil.getSession().set(TenantContext.TENANT_SESSION_KEY, user.tenantId());
		StpUtil.getSession().set(AuthConstants.MUST_CHANGE_PASSWORD_SESSION_KEY,
			com.mugsun.boot.security.SecurityPolicyService.isMustChangePassword(user.mustChangePassword()));
		enforceMaxOnline(user.id(), client.maxOnline());
		String accessToken = StpUtil.getTokenValue();
		String refreshToken = authTokenSessionService.issueRefresh(
			user.id(), user.tenantId(), client.clientId(), accessToken, accessTimeout, user.sessionEpoch());
		Map<String, Object> resp = new java.util.LinkedHashMap<>();
		resp.put("token", accessToken);
		resp.put("refreshToken", refreshToken);
		resp.put("expiresIn", accessTimeout);
		return resp;
	}

	public Map<String, Object> issueToken(AuthAccount user, ClientPolicy client, HttpServletRequest request, String logMsg) {
		return issueToken(user, client, request, logMsg, "password");
	}

	public Map<String, Object> issueToken(AuthAccount user, ClientPolicy client, HttpServletRequest request,
										  String logMsg, String grantType) {
		Map<String, Object> resp = issueSession(user, client, request);
		saveLoginLog(user.username(), request, client.clientId(), user.tenantId(), 1, logMsg, grantType);
		return resp;
	}

	public void logout() {
		String tokenValue = StpUtil.getTokenValue();
		StpUtil.logout();
		if (tokenValue != null && !tokenValue.isBlank()) {
			// 同步回收该端 refresh（踢下线监听亦会回收，此处显式双保险，幂等）
			authTokenSessionService.revokeByAccessToken(tokenValue);
			wsMessageSender.closeUser(null, tokenValue, "已登出");
		}
	}

	public String decodePassword(String raw) {
		if (raw == null || raw.isBlank()) {
			return raw;
		}
		if (!gmCryptoConfig.isGmEnabled()) {
			// 国密关闭 = 明文口令，生产只接受 HTTPS 请求
			plaintextTlsGate.requireTls();
			return raw;
		}
		return com.mugsun.boot.common.crypto.Sm2Util.decrypt(raw);
	}

	public String decodePasswordNormalized(String raw) {
		try {
			return decodePassword(raw);
		} catch (PlaintextPasswordTlsGate.InsecureTransportException e) {
			throw e;
		} catch (Exception e) {
			throw new ServiceException("请求参数无效。请刷新页面后再试");
		}
	}

	public void assertUserLoginable(AuthAccount user, String username, HttpServletRequest request, String clientId) {
		assertUserLoginable(user, username, request, clientId, "password");
	}

	public void assertUserLoginable(AuthAccount user, String username, HttpServletRequest request,
									String clientId, String grantType) {
		if (user.status() == null || user.status() != 1) {
			saveLoginLog(username, request, clientId, user.tenantId(), 0, "账号已停用", grantType);
			throw new ServiceException("账号已停用，请联系管理员");
		}
	}

	public void saveLoginLog(String username, HttpServletRequest request, String device, String tenantId,
							 int status, String msg) {
		saveLoginLog(username, request, device, tenantId, status, msg, null);
	}

	void saveSmsFailure(String phone, HttpServletRequest request, String device, String message) {
		writeLoginLog(ContactMask.phone(phone), request, device, TenantConstants.DEFAULT_TENANT_ID,
			0, message, "sms", loginLockService.keyOf("phone", phone));
	}

	public void saveLoginLog(String username, HttpServletRequest request, String device, String tenantId,
							 int status, String msg, String grantType) {
		boolean phone = ContactMask.phoneLike(username);
		String reference = phone ? loginLockService.keyForLogin(tenantId, username, ClientIpResolver.clientIp(request)) : null;
		writeLoginLog(phone ? ContactMask.phone(username) : username, request, device, tenantId,
			status, msg, grantType, reference);
	}

	private void writeLoginLog(String username, HttpServletRequest request, String device, String tenantId,
							   int status, String msg, String grantType, String reference) {
		String ip = ClientIpResolver.clientIp(request);
		String ua = truncateUa(request);
		String browser = null;
		String os = null;
		if (ua != null && !ua.isBlank()) {
			cn.hutool.http.useragent.UserAgent agent = cn.hutool.http.useragent.UserAgentUtil.parse(ua);
			browser = agent.getBrowser() == null ? null : agent.getBrowser().getName();
			os = agent.getOs() == null ? null : agent.getOs().getName();
		}
		loginLogSink.record(new LoginLogEntry(
			username,
			ip,
			ua,
			browser,
			os,
			ipRegionService.resolve(ip),
			device,
			tenantId,
			status,
			msg,
			grantType == null || grantType.isBlank() ? null : grantType.trim(),
			LocalDateTime.now(),
			reference
		));
	}

	public String truncateUa(HttpServletRequest request) {
		String ua = request.getHeader("User-Agent");
		return ua != null && ua.length() > MonitorConstants.UA_MAX_LEN
			? ua.substring(0, MonitorConstants.UA_MAX_LEN) : ua;
	}

	private void enforceMaxOnline(long userId, Integer maxOnline) {
		if (maxOnline == null || maxOnline <= 0) {
			return;
		}
		java.util.List<String> tokens = StpUtil.getTokenValueListByLoginId(userId);
		int excess = tokens.size() - maxOnline;
		for (int i = 0; i < excess; i++) {
			StpUtil.kickoutByTokenValue(tokens.get(i));
		}
	}

	private String twoFactorContact(AuthAccount user) {
		String channel = securityPolicyService.getTwoFactorChannel();
		if ("sms".equals(channel)) {
			return user.phone();
		}
		return user.email();
	}
}
