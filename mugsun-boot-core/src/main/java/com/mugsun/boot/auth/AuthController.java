package com.mugsun.boot.auth;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.stp.StpUtil;
import cn.hutool.core.util.IdUtil;
import com.mugsun.boot.auth.spi.AuthAccount;
import com.mugsun.boot.auth.spi.AuthAccountPort;
import com.mugsun.boot.common.constant.AuthConstants;
import com.mugsun.boot.common.constant.ClientConstants;
import com.mugsun.boot.common.constant.MonitorConstants;
import com.mugsun.boot.common.constant.RoleConstants;
import com.mugsun.boot.common.constant.TenantConstants;
import com.mugsun.boot.security.SecurityPolicyService;
import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.exception.ServiceException;
import com.mugsun.boot.tenant.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import com.mugsun.boot.auth.register.RegisterGate;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 认证：登录 / 登出 / 当前用户。登录含失败锁定与登录日志留痕。
 */
@RestController
@RequestMapping("/auth")
public class AuthController {

	private final AuthAccountPort authAccountPort;
	private final PasswordEncoder passwordEncoder;
	private final LoginLockService loginLockService;
	private final AuthLoginService authLoginService;
	private final SecurityPolicyService securityPolicyService;
	private final TwoFactorService twoFactorService;
	private final com.mugsun.boot.common.sms.SmsGateway smsService;
	private final com.mugsun.boot.system.service.SocialService socialService;
	private final com.mugsun.boot.client.ClientService clientService;
	private final com.mugsun.boot.tenant.TenantValidator tenantValidator;
	private final com.mugsun.boot.common.crypto.GmCryptoConfig gmCryptoConfig;
	private final com.mugsun.boot.social.SocialProperties socialProperties;
	private final com.mugsun.boot.websocket.WsMessageSender wsMessageSender;
	private final ForgetPasswordService forgetPasswordService;
	private final com.mugsun.boot.common.module.GisModuleStatus gisModuleStatus;
	private final com.mugsun.boot.common.module.TrackModuleStatus trackModuleStatus;
	private final com.mugsun.boot.common.module.AiModuleStatus aiModuleStatus;
	private final com.mugsun.boot.system.service.AvatarBinder avatarBinder;
	private final com.mugsun.boot.captcha.CaptchaGate captchaGate;
	private final AuthTokenSessionService authTokenSessionService;

	public AuthController(AuthAccountPort authAccountPort, PasswordEncoder passwordEncoder,
						  LoginLockService loginLockService, AuthLoginService authLoginService,
						  com.mugsun.boot.security.SecurityPolicyService securityPolicyService,
						  TwoFactorService twoFactorService,
						  com.mugsun.boot.common.sms.SmsGateway smsService,
						  com.mugsun.boot.system.service.SocialService socialService,
						  com.mugsun.boot.client.ClientService clientService,
						  com.mugsun.boot.tenant.TenantValidator tenantValidator,
						  com.mugsun.boot.common.crypto.GmCryptoConfig gmCryptoConfig,
						  com.mugsun.boot.social.SocialProperties socialProperties,
						  com.mugsun.boot.websocket.WsMessageSender wsMessageSender,
						  ForgetPasswordService forgetPasswordService,
						  com.mugsun.boot.common.module.GisModuleStatus gisModuleStatus,
						  com.mugsun.boot.common.module.TrackModuleStatus trackModuleStatus,
						  com.mugsun.boot.common.module.AiModuleStatus aiModuleStatus,
						  com.mugsun.boot.system.service.AvatarBinder avatarBinder,
						  com.mugsun.boot.captcha.CaptchaGate captchaGate,
						  AuthTokenSessionService authTokenSessionService) {
		this.authTokenSessionService = authTokenSessionService;
		this.captchaGate = captchaGate;
		this.authAccountPort = authAccountPort;
		this.passwordEncoder = passwordEncoder;
		this.loginLockService = loginLockService;
		this.authLoginService = authLoginService;
		this.securityPolicyService = securityPolicyService;
		this.twoFactorService = twoFactorService;
		this.smsService = smsService;
		this.socialService = socialService;
		this.clientService = clientService;
		this.tenantValidator = tenantValidator;
		this.gmCryptoConfig = gmCryptoConfig;
		this.socialProperties = socialProperties;
		this.wsMessageSender = wsMessageSender;
		this.forgetPasswordService = forgetPasswordService;
		this.avatarBinder = avatarBinder;
		this.gisModuleStatus = gisModuleStatus;
		this.trackModuleStatus = trackModuleStatus;
		this.aiModuleStatus = aiModuleStatus;
	}

	/** SM2 传输公钥：前端登录/改密/注册前取此公钥加密密码；gmEnabled=false 时前端明文传输 */
	@GetMapping("/sm2-public-key")
	public R<Map<String, Object>> sm2PublicKey() {
		Map<String, Object> data = new java.util.HashMap<>();
		data.put("gmEnabled", gmCryptoConfig.isGmEnabled());
		data.put("publicKey", gmCryptoConfig.isGmEnabled()
			? com.mugsun.boot.common.crypto.Sm2Util.publicKey() : null);
		return R.data(data);
	}

	/** 传输密码解密：国密开关开启时按 SM2 解密（前端 sm-crypto 公钥加密），否则原样明文（生产须 HTTPS） */
	private String decodePassword(String raw) {
		// 与 AuthLoginService 共用一套：国密关闭时生产只接受 HTTPS（PlaintextPasswordTlsGate）
		return authLoginService.decodePassword(raw);
	}

	/** 登录通道统一闸门：停用账号（status≠1）禁止一切方式登录并留痕（停用=封号，与踢会话联动） */
	private void assertUserLoginable(AuthAccount user, String username, HttpServletRequest request, String clientId) {
		if (user.status() == null || user.status() != 1) {
			authLoginService.saveLoginLog(username, request, clientId, user.tenantId(), 0, "账号已停用", "password");
			throw new ServiceException("账号已停用，请联系管理员");
		}
	}

	/** SM2 解密归一化：解密失败（明文/坏密文/格式错）一律报中性参数错误，不暴露密文内部细节 */
	private String decodePasswordNormalized(String raw) {
		try {
			return decodePassword(raw);
		} catch (PlaintextPasswordTlsGate.InsecureTransportException e) {
			throw e;
		} catch (Exception e) {
			throw new ServiceException("请求参数无效。请刷新页面后再试");
		}
	}

	@PostMapping("/login")
	public R<Map<String, Object>> login(@RequestBody LoginDTO dto, HttpServletRequest request) {
		String username = dto.getUsername();
		if (username == null || username.isBlank()) {
			throw new ServiceException("账号或密码错误。请核对账号和密码后再登录");
		}
		com.mugsun.boot.client.spi.ClientPolicy client = clientService.loadClient(dto.getClientId());
		// 行为验证码：按服务端解析的租户/客户端判定（全局开关 AND 租户开关，客户端开关不参与），需要时核销一次性 captchaToken
		captchaGate.check(com.mugsun.boot.captcha.CaptchaGate.SCENE_LOGIN, client,
			com.mugsun.boot.captcha.CaptchaGate.normalizeTenant(dto.getTenantId()), dto.getCaptchaToken(), request);
		// 与验证码判定使用同一规范化结果（trim），避免判定租户与登录租户不一致
		String tenantId = com.mugsun.boot.captcha.CaptchaGate.normalizeTenant(dto.getTenantId());
		// 锁定按「租户+账号」维度：多租户同名账号（各租户 admin）独立计数，防跨租户连锁锁死
		String lockKey = loginLockService.keyForLogin(tenantId, username, com.mugsun.boot.common.web.ClientIpResolver.clientIp(request));
		loginLockService.assertNotLocked(lockKey);
		AuthAccount user = authAccountPort.findByTenantAndUsername(tenantId, username);
		String rawPassword;
		try {
			rawPassword = decodePassword(dto.getPassword());
		} catch (PlaintextPasswordTlsGate.InsecureTransportException e) {
			throw e;
		} catch (Exception e) {
			// SM2 解密失败与密码错误归一，避免暴露「密文格式/是否加密」的探测预言机
			rawPassword = null;
		}
		if (user == null || rawPassword == null || !passwordEncoder.matches(rawPassword, user.password())) {
			loginLockService.recordFail(lockKey);
			authLoginService.saveLoginLog(username, request, client.clientId(), tenantId, 0, "账号或密码错误。请核对账号和密码后再登录", "password");
			throw new ServiceException("账号或密码错误。请核对账号和密码后再登录");
		}
		// 租户生命周期校验后置（密码通过后才判定），避免「租户不存在/停用」成为租户枚举预言机
		String tenantInvalid = tenantValidator.validate(tenantId);
		if (tenantInvalid != null) {
			authLoginService.saveLoginLog(username, request, client.clientId(), tenantId, 0, tenantInvalid, "password");
			throw new ServiceException(tenantInvalid);
		}
		// 停用账号禁止登录（停用=封号语义，全通道统一）
		assertUserLoginable(user, username, request, client.clientId());
		loginLockService.clear(lockKey);
		// 历史 {bcrypt} / 裸 BCrypt 哈希透明重哈希升级至 {argon2}
		authLoginService.upgradePasswordIfNeeded(user, rawPassword);
		// 双因子登录（默认关闭）：密码通过后下发二次验证码，暂不发 token。三条登录通道共用这一道挑战
		Map<String, Object> challengeResp =
			twoFactorChallengeIfEnabled(user, request, client.clientId(), "password");
		if (challengeResp != null) {
			return R.data(challengeResp);
		}
		// 发会话统一收口：短时效 access + refresh 双令牌（签发处钳制有效期、终端 IP/UA 落扩展、最大在线数踢最旧均在内）
		Map<String, Object> session = authLoginService.issueSession(user, client, request);
		authLoginService.saveLoginLog(username, request, client.clientId(), user.tenantId(), 1, "登录成功", "password");
		return R.data(session);
	}

	/** 双因子二次校验：验证码正确才发 token */
	@PostMapping("/two-factor")
	public R<Map<String, Object>> twoFactor(@RequestBody Map<String, String> body, HttpServletRequest request) {
		Long userId = twoFactorService.verify(body.get("twoFactorToken"), body.get("code"));
		AuthAccount user = authAccountPort.findById(userId);
		assertUserLoginable(user, user.username(), request, ClientConstants.DEFAULT_CLIENT_ID);
		Map<String, Object> session = finishLogin(user, ClientConstants.DEFAULT_CLIENT_ID, request);
		authLoginService.saveLoginLog(user.username(), request, ClientConstants.DEFAULT_CLIENT_ID, user.tenantId(), 1, "双因子登录成功", "password");
		return R.data(session);
	}

	/**
	 * 双因子挑战收口：策略开启时给已通过第一道校验的用户下发二次验证码并返回待验证响应，
	 * 未开启返回 null 由调用方继续发会话。账密、短信、社交三条登录通道都先过这道关——
	 * 以前短信/社交绕过它直接发完整会话，等于双因子只挡一道门。
	 * 通道选择同账密登录：sms 渠道发到手机号、其余发到邮箱（邮箱渠道下光持有手机号已进不来）。
	 */
	private Map<String, Object> twoFactorChallengeIfEnabled(AuthAccount user, HttpServletRequest request,
			String clientId, String loginType) {
		if (!twoFactorService.isRequiredForUser(user.id())) {
			return null;
		}
		String[] challenge = twoFactorService.challenge(user.id(), twoFactorContact(user));
		authLoginService.saveLoginLog(user.username(), request, clientId, user.tenantId(), 1, "登录待二次验证", loginType);
		Map<String, Object> resp = new java.util.HashMap<>();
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

	/** 发会话收尾收口：短信/社交/双因子通道共用，委托统一签发口发双令牌（有效期按设备类型对应客户端策略钳制） */
	private Map<String, Object> finishLogin(AuthAccount user, String deviceType, HttpServletRequest request) {
		return authLoginService.issueSession(user, clientService.loadClient(deviceType), request);
	}

	/** 双因子收件地址解析：sms 渠道取手机号，其余取邮箱（V53 起 sys_user 有 email 列） */
	private String twoFactorContact(AuthAccount user) {
		String channel = securityPolicyService.getTwoFactorChannel();
		if ("sms".equals(channel)) {
			return user.phone();
		}
		return user.email();
	}

	private RegisterGate registerGate;

	@Autowired
	void setRegisterGate(RegisterGate registerGate) {
		this.registerGate = registerGate;
	}

	private AccountCancellationService accountCancellationService;

	@Autowired
	void setAccountCancellationService(AccountCancellationService accountCancellationService) {
		this.accountCancellationService = accountCancellationService;
	}

	/** 自助注册：用户名唯一 + BCrypt + 默认租户，建号后可登录。注册模式非 OPEN 时 404（与未映射路径一致）；按 IP、账号、手机号限流 */
	@PostMapping("/register")
	public R<Void> register(@RequestBody RegisterDTO dto, HttpServletRequest request)
			throws org.springframework.web.servlet.resource.NoResourceFoundException {
		if (!registerGate.isOpen()) {
			throw new org.springframework.web.servlet.resource.NoResourceFoundException(
				org.springframework.http.HttpMethod.POST, request.getRequestURI(), request.getRequestURI());
		}
		registerGate.checkRate(com.mugsun.boot.common.web.ClientIpResolver.clientIp(request),
			dto == null ? null : dto.getUsername(), dto == null ? null : dto.getPhone());
		if (dto.getUsername() == null || dto.getUsername().isBlank()
			|| dto.getPassword() == null || dto.getPassword().isBlank()) {
			throw new ServiceException("用户名和密码不能为空。请填上用户名和密码后再注册");
		}
		// 验证码前置（防批量注册/手机号冒注）
		captchaGate.check(com.mugsun.boot.captcha.CaptchaGate.SCENE_REGISTER, captchaGate.resolveClient(null),
			TenantConstants.DEFAULT_TENANT_ID, dto.getCaptchaToken(), request);
		// 手机号格式校验（短信登录按号取人，脏号即冒注/混淆面）
		if (dto.getPhone() != null && !dto.getPhone().isBlank() && !dto.getPhone().matches("^1\\d{10}$")) {
			throw new ServiceException("手机号格式不正确。请改成 11 位、以 1 开头的手机号后再注册");
		}
		// 传输密码 SM2 解密（国密开关开启时），解密失败归一为参数无效（不暴露密文细节）
		String rawPassword = decodePasswordNormalized(dto.getPassword());
		// 等保密码复杂度校验（min-length + 大小写/数字/特殊字符组合，策略可后台改）
		securityPolicyService.validateComplexity(rawPassword);
		String tenantId = TenantConstants.DEFAULT_TENANT_ID;
		if (authAccountPort.existsByTenantAndUsername(tenantId, dto.getUsername())) {
			throw new ServiceException("用户名已存在，请更换其他用户名后重新注册");
		}
		String nickname = (dto.getNickname() == null || dto.getNickname().isBlank()) ? dto.getUsername() : dto.getNickname();
		String encoded = passwordEncoder.encode(rawPassword);
		Long userId = authAccountPort.registerUserWithRole(
			tenantId, dto.getUsername(), nickname, encoded, dto.getPhone(),
			securityPolicyService.getRegisterRoleCode());
		securityPolicyService.logPassword(userId, encoded);
		return R.success("注册成功");
	}

	/** 忘记密码：发送邮箱重置验证码（行为验证码防爆破；账号不存在同样返回成功防枚举，仅日志留痕） */
	@PostMapping("/forget-code")
	public R<Void> forgetCode(@RequestBody ForgetCodeDTO dto, HttpServletRequest request) {
		if (dto.username() == null || dto.username().isBlank()) {
			throw new ServiceException("账号不能为空。请填上账号后再获取验证码");
		}
		String tenantId = (dto.tenantId() == null || dto.tenantId().isBlank())
			? TenantConstants.DEFAULT_TENANT_ID : dto.tenantId().trim();
		captchaGate.check(com.mugsun.boot.captcha.CaptchaGate.SCENE_FORGET, captchaGate.resolveClient(null),
			tenantId, dto.captchaToken(), request);
		forgetPasswordService.sendCode(dto.username().trim(), tenantId);
		return R.success("如账号存在，验证码已发送至绑定邮箱");
	}

	/** 忘记密码：凭邮箱验证码重置密码（新密码 SM2 解密 + 复杂度/历史校验，重置即全端下线） */
	@PostMapping("/forget-reset")
	public R<Void> forgetReset(@RequestBody ForgetResetDTO dto) {
		if (dto.username() == null || dto.username().isBlank()
			|| dto.code() == null || dto.code().isBlank()
			|| dto.newPassword() == null || dto.newPassword().isBlank()) {
			throw new ServiceException("账号、验证码与新密码不能为空。请填上账号、验证码和新密码后再重置");
		}
		String tenantId = (dto.tenantId() == null || dto.tenantId().isBlank())
			? TenantConstants.DEFAULT_TENANT_ID : dto.tenantId().trim();
		// 传输密码 SM2 解密（国密开关开启时），解密失败归一为参数无效
		String rawPassword = decodePasswordNormalized(dto.newPassword());
		forgetPasswordService.resetPassword(dto.username().trim(), tenantId, dto.code().trim(), rawPassword);
		return R.success("密码已重置，请使用新密码登录");
	}

	/** 短信验证码发送：支持 purpose=login（默认公开+滑块）与 purpose=cancel（强制登录+仅发本人绑定手机） */
	@PostMapping("/sms-code")
	public R<Map<String, Object>> smsCode(@RequestBody(required = false) Map<String, String> body,
										  HttpServletRequest request) {
		String rawPurpose = body == null ? null : body.get("purpose");
		String purpose = (rawPurpose == null || rawPurpose.isBlank())
			? com.mugsun.boot.common.sms.SmsGateway.PURPOSE_LOGIN
			: rawPurpose.trim().toLowerCase(java.util.Locale.ROOT);
		if (!com.mugsun.boot.common.sms.SmsGateway.PURPOSE_LOGIN.equals(purpose)
			&& !com.mugsun.boot.common.sms.SmsGateway.PURPOSE_CANCEL.equals(purpose)) {
			throw new ServiceException("不支持的短信验证码用途");
		}
		if (com.mugsun.boot.common.sms.SmsGateway.PURPOSE_CANCEL.equals(purpose)) {
			StpUtil.checkLogin();
			AuthAccount user = authAccountPort.findById(StpUtil.getLoginIdAsLong());
			if (user == null) {
				throw new ServiceException("账号不存在或已注销");
			}
			String boundPhone = com.mugsun.boot.common.sms.SmsGateway.normalizePhone(user.phone());
			if (boundPhone == null) {
				throw new ServiceException("当前账号未绑定手机号，请改用密码确认注销");
			}
			String rawPhone = body == null ? null : body.get("phone");
			if (rawPhone != null && !rawPhone.isBlank()
				&& !boundPhone.equals(com.mugsun.boot.common.sms.SmsGateway.normalizePhone(rawPhone))) {
				throw new ServiceException("只能向当前账号绑定的手机号发送注销验证码");
			}
			captchaGate.hitSmsBurstIp(request);
			captchaGate.checkSmsQuota(boundPhone, request);
			captchaGate.hitSmsBurstPhone(boundPhone);
			captchaGate.takeSmsQuota(boundPhone, request);
			try {
				smsService.sendCode(boundPhone, com.mugsun.boot.common.sms.SmsGateway.PURPOSE_CANCEL);
			} catch (RuntimeException e) {
				captchaGate.smsSendFailed(boundPhone, request, e);
				throw e;
			}
			Map<String, Object> resp = new java.util.HashMap<>();
			if (smsService.isShowCode()) {
				resp.put("code", smsService.peekCode(boundPhone, com.mugsun.boot.common.sms.SmsGateway.PURPOSE_CANCEL));
			}
			return R.data(resp);
		}
		String phone = com.mugsun.boot.common.sms.SmsGateway.normalizePhone(body == null ? null : body.get("phone"));
		if (phone == null) {
			throw new ServiceException("手机号不能为空。请填上手机号后再获取验证码");
		}
		// ⓪ 宽松短窗口频率限制：单 IP 每分钟（含无 token 请求，60 秒自动恢复）
		captchaGate.hitSmsBurstIp(request);
		// ① 只读查配额（不计数）：已超额时不消耗 captchaToken
		captchaGate.checkSmsQuota(phone, request);
		// ② 原子核销 captchaToken（防短信轰炸）；是否需要只看全局开关，不采信请求里的 tenantId。无/无效 token 不计数
		captchaGate.check(com.mugsun.boot.captcha.CaptchaGate.SCENE_SMS,
			captchaGate.resolveClient(body == null ? null : body.get("clientId")),
			com.mugsun.boot.captcha.CaptchaGate.NO_TENANT, body == null ? null : body.get("captchaToken"), request);
		// ②' 手机号短窗口：仅在 token 核销成功后计数（无/无效 token 不计入，防止锁住受害号码）
		captchaGate.hitSmsBurstPhone(phone);
		// ③ 原子「未超上限才计数」（单手机号每天、单 IP 每小时；叠加短信服务里同号 60s 节流）
		captchaGate.takeSmsQuota(phone, request);
		// ④ 发送；失败不退计数，写审计
		try {
			smsService.sendCode(phone);
		} catch (RuntimeException e) {
			captchaGate.smsSendFailed(phone, request, e);
			throw e;
		}
		Map<String, Object> resp = new java.util.HashMap<>();
		if (smsService.isShowCode()) {
			resp.put("code", smsService.peekCode(phone));
		}
		return R.data(resp);
	}

	/** 短信登录：校验验证码 + 按手机号查用户 + 发 token */
	@PostMapping("/sms-login")
	public R<Map<String, Object>> smsLogin(@RequestBody Map<String, String> body, HttpServletRequest request) {
		String phone = com.mugsun.boot.common.sms.SmsGateway.normalizePhone(body.get("phone"));
		String code = body.get("code");
		if (phone == null) {
			throw new ServiceException("手机号不能为空。请填上手机号后再获取验证码或登录");
		}
		// 验证码已前移到 /auth/sms-code（发短信前核销 captchaToken），这里不再校验
		// 纳入失败锁定（按手机号维度）
		String lockKey = loginLockService.keyOf("phone", phone);
		loginLockService.assertNotLocked(lockKey);
		if (!smsService.verifyCode(phone, code)) {
			loginLockService.recordFail(lockKey);
			authLoginService.saveLoginLog(phone, request, ClientConstants.DEFAULT_CLIENT_ID, TenantConstants.DEFAULT_TENANT_ID, 0, "短信验证码错误", "sms");
			throw new ServiceException("手机号或验证码错误。请核对手机号和验证码后再登录");
		}
		// 带了租户就按 tenant_id+phone 定位：同一手机号在多个租户都有账号时不许「最新建号的独占短信登录」。
		// 没带租户的历史调用方仍按手机号取最新一条（过渡：新前端都带 tenantId 同账密登录的口径）。
		String requestedTenant = body.get("tenantId");
		AuthAccount user = requestedTenant != null && !requestedTenant.isBlank()
			? authAccountPort.findByTenantAndPhone(
				com.mugsun.boot.captcha.CaptchaGate.normalizeTenant(requestedTenant), phone)
			: authAccountPort.findLatestByPhone(phone);
		// 话术归一：未注册/其他失败同质，防手机号枚举
		if (user == null) {
			loginLockService.recordFail(lockKey);
			authLoginService.saveLoginLog(phone, request, ClientConstants.DEFAULT_CLIENT_ID, TenantConstants.DEFAULT_TENANT_ID, 0, "手机号未注册", "sms");
			throw new ServiceException("手机号或验证码错误。请核对手机号和验证码后再登录");
		}
		// 登录层租户生命周期校验：停用/过期的租户禁止短信登录
		String smsTenantInvalid = tenantValidator.validate(user.tenantId());
		if (smsTenantInvalid != null) {
			authLoginService.saveLoginLog(user.username(), request, ClientConstants.DEFAULT_CLIENT_ID, user.tenantId(), 0, smsTenantInvalid, "sms");
			throw new ServiceException(smsTenantInvalid);
		}
		assertUserLoginable(user, user.username(), request, ClientConstants.DEFAULT_CLIENT_ID);
		loginLockService.clear(lockKey);
		// 双因子开启时短信登录同样先停在二次验证码，不直接发完整会话
		Map<String, Object> challengeResp = twoFactorChallengeIfEnabled(
			user, request, ClientConstants.DEFAULT_CLIENT_ID, "sms");
		if (challengeResp != null) {
			return R.data(challengeResp);
		}
		Map<String, Object> session = finishLogin(user, ClientConstants.DEFAULT_CLIENT_ID, request);
		authLoginService.saveLoginLog(user.username(), request, ClientConstants.DEFAULT_CLIENT_ID, user.tenantId(), 1, "短信登录成功", "sms");
		return R.data(session);
	}

	/** 社交登录来源清单：已配置真实源（clientId/secret 已填）+ mock 是否允许；
	 *  登录页据此渲染——有真实源显示真实按钮、无则整区隐藏，mock 按钮前端维持 DEV-only */
	@GetMapping("/social/sources")
	public R<Map<String, Object>> socialSources() {
		java.util.List<String> sources = new java.util.ArrayList<>();
		if (socialProperties.isEnabled()) {
			socialProperties.getType().forEach((key, cfg) -> {
				if (key == null || "mock".equalsIgnoreCase(key) || cfg == null) {
					return;
				}
				if (cfg.getClientId() != null && !cfg.getClientId().isBlank()
					&& cfg.getClientSecret() != null && !cfg.getClientSecret().isBlank()) {
					sources.add(key);
				}
			});
		}
		boolean mockAllowed = socialProperties.isEnabled() && socialProperties.isMockEnabled()
			&& socialProperties.getType().containsKey("mock");
		Map<String, Object> data = new java.util.HashMap<>();
		data.put("sources", sources);
		data.put("mockEnabled", mockAllowed);
		return R.data(data);
	}

	/** 社交登录入口：生成第三方授权跳转地址（state 落 Redis 防 CSRF），前端跳转此地址。这里发的 state 只能用来登录 */
	@GetMapping("/social/render/{source}")
	public R<Map<String, Object>> socialRender(@PathVariable String source) {
		return R.data(Map.of("authorizeUrl", socialService.renderAuthUrl(source)));
	}

	/** 绑定入口：要求已登录，state 记下当前用户，/social/bind 只接受本人从这里发起的 state */
	@GetMapping("/social/bind-render/{source}")
	@SaCheckLogin
	public R<Map<String, Object>> socialBindRender(@PathVariable String source) {
		return R.data(Map.of("authorizeUrl", socialService.renderBindUrl(source, StpUtil.getLoginIdAsLong())));
	}

	/** 本地 mock 授权页：模拟第三方放行，生成 code 回跳前端回调地址（仅 mockEnabled 的 dev 联调；
	 *  redirect_uri 必须等于该来源登记值，防开放重定向） */
	@GetMapping("/social/mock-authorize")
	public void socialMockAuthorize(@RequestParam("redirect_uri") String redirectUri,
									@RequestParam String state, HttpServletResponse response) throws IOException {
		com.mugsun.boot.social.SocialProperties.ClientConfig mockCfg = socialProperties.getType().get("mock");
		if (!socialProperties.isEnabled() || !socialProperties.isMockEnabled() || mockCfg == null) {
			throw new ServiceException("模拟第三方登录未启用（仅限本地联调），请使用已配置的真实登录方式或联系管理员");
		}
		String registeredRedirect = mockCfg.getRedirectUri();
		if (!registeredRedirect.equals(redirectUri)) {
			throw new ServiceException("回调地址不合法");
		}
		String code = "mockcode-" + IdUtil.fastSimpleUUID();
		String sep = registeredRedirect.contains("?") ? "&" : "?";
		response.sendRedirect(registeredRedirect + sep + "code=" + code + "&state="
			+ URLEncoder.encode(state, StandardCharsets.UTF_8));
	}

	/**
	 * 社交登录：只收 source+code+state，openId 由服务端凭 code 换取（杜绝越权）。
	 * 未绑定账号的自动开户跟自助注册同一个闸门（{@link RegisterGate#isOpen()}）：
	 * 注册关闭时只许已绑定账号登录，不认请求体里自填的 clientType——那没有任何凭证，
	 * 任意未绑定第三方身份自填 app 就能在平台租户建号拿会话，等于注册关闭也没关。
	 * 解析出用户后先过双因子挑战（开启时），通过才发会话，与账密/短信同一道收口。
	 */
	@PostMapping("/social/login")
	public R<Map<String, Object>> socialLogin(@RequestBody Map<String, String> body, HttpServletRequest request) {
		String source = body.get("source");
		String code = body.get("code");
		String state = body.get("state");
		if (source == null || source.isBlank() || code == null || code.isBlank()) {
			throw new ServiceException("社交来源与授权码不能为空。请填上来源和授权码后再登录或绑定");
		}
		boolean autoRegister = registerGate != null && registerGate.isOpen();
		com.mugsun.boot.auth.spi.AuthAccount socialUser =
			socialService.resolveLoginUser(source, code, state, autoRegister);
		Map<String, Object> challengeResp = twoFactorChallengeIfEnabled(
			socialUser, request, ClientConstants.DEFAULT_CLIENT_ID, "social");
		if (challengeResp != null) {
			return R.data(challengeResp);
		}
		Map<String, Object> session = finishLogin(socialUser, ClientConstants.DEFAULT_CLIENT_ID, request);
		authLoginService.saveLoginLog(socialUser.username(), request,
			ClientConstants.DEFAULT_CLIENT_ID, socialUser.tenantId(), 1, "社交登录成功", "social");
		return R.data(session);
	}

	/** 当前登录用户绑定社交账号：同样只收 code+state，服务端换 openId；state 必须是本人从 /social/bind-render 发起的 */
	@PostMapping("/social/bind")
	@SaCheckLogin
	public R<Void> socialBind(@RequestBody Map<String, String> body) {
		String source = body.get("source");
		String code = body.get("code");
		String state = body.get("state");
		if (source == null || source.isBlank() || code == null || code.isBlank()) {
			throw new ServiceException("社交来源与授权码不能为空。请填上来源和授权码后再登录或绑定");
		}
		socialService.bindByCode(StpUtil.getLoginIdAsLong(), source, code, state);
		return R.success("绑定成功");
	}

	/** 当前登录用户解绑某来源社交账号 */
	@DeleteMapping("/social/unbind/{source}")
	@SaCheckLogin
	public R<Void> socialUnbind(@PathVariable String source) {
		socialService.unbind(StpUtil.getLoginIdAsLong(), source);
		return R.success("解绑成功");
	}

	/** UA 截断（登录日志/终端扩展数据共用，超 500 截断） */
	private String truncateUa(HttpServletRequest request) {
		String ua = request.getHeader("User-Agent");
		return ua != null && ua.length() > MonitorConstants.UA_MAX_LEN
			? ua.substring(0, MonitorConstants.UA_MAX_LEN) : ua;
	}

	@PostMapping("/logout")
	public R<Void> logout(@RequestBody(required = false) Map<String, String> body) {
		// 客户端可携带 refreshToken 撤销该端刷新会话（access 已过期时仅靠 refresh 也能撤销其令牌族当前值）
		if (body != null && body.get("refreshToken") != null && !body.get("refreshToken").isBlank()) {
			authTokenSessionService.revokeByRefresh(body.get("refreshToken"));
		}
		// 登出即断开该端推送连接（服务端兜底，非合作客户端不可续收推送）
		String tokenValue = StpUtil.getTokenValue();
		StpUtil.logout();
		if (tokenValue != null && !tokenValue.isBlank()) {
			authTokenSessionService.revokeByAccessToken(tokenValue);
			wsMessageSender.closeUser(null, tokenValue, "已登出");
		}
		return R.success("已登出");
	}

	/** 超管切换查看租户：落 Sa-Token 会话，跨请求生效（含异步/定时透传），登出即随会话销毁复位。-1 查看全部 */
	@PostMapping("/switch-tenant/{tenantId}")
	@SaCheckLogin
	public R<Void> switchTenant(@PathVariable String tenantId) {
		// 仅平台超管（平台租户 000000 + admin 角色）可切换租户视图，杜绝自助注册用户凭 000000 会话跨租户逃逸
		if (!TenantContext.isPlatformSuperAdmin()) {
			throw new ServiceException("仅平台超管可切换租户视图。请联系管理员");
		}
		StpUtil.getSession().set(TenantContext.SWITCH_KEY, tenantId);
		return R.success("已切换租户视图");
	}

	/** 复位租户切换，回本租户视图 */
	@PostMapping("/switch-tenant/reset")
	@SaCheckLogin
	public R<Void> switchTenantReset() {
		StpUtil.getSession().delete(TenantContext.SWITCH_KEY);
		return R.success("已复位租户视图");
	}

	@GetMapping("/info")
	@SaCheckLogin
	public R<Map<String, Object>> info() {
		AuthAccount user = authAccountPort.findById(StpUtil.getLoginIdAsLong());
		if (user == null) {
			StpUtil.logout();
			throw new ServiceException("登录已失效，请重新登录");
		}
		Map<String, Object> data = new java.util.HashMap<>();
		data.put("userId", user.id());
		data.put("userName", user.username());
		data.put("nickName", user.nickname() == null ? user.username() : user.nickname());
		// 真实角色/权限下发（经 MugsunStpInterface 从 用户→角色→菜单权限 派生）
		java.util.List<String> realRoles = StpUtil.getRoleList();
		java.util.LinkedHashSet<String> roles = new java.util.LinkedHashSet<>(realRoles);
		// 前端菜单门控伪角色按真实身份派生（不再对所有人无条件注入，杜绝普通用户菜单越权可见）：
		// 平台超管(000000+admin)→R_SUPER+R_ADMIN；租户管理员(admin 角色)→R_ADMIN；普通用户→均无（仅见未门控页）
		if (TenantContext.isPlatformSuperAdmin()) {
			roles.add(RoleConstants.FRONT_SUPER);
			roles.add(RoleConstants.FRONT_ADMIN);
		} else if (realRoles.contains(RoleConstants.ADMIN)) {
			roles.add(RoleConstants.FRONT_ADMIN);
		}
		data.put("roles", new java.util.ArrayList<>(roles));
		data.put("buttons", StpUtil.getPermissionList());
		data.put("needChangePassword", SecurityPolicyService.isMustChangePassword(user.mustChangePassword())
			|| securityPolicyService.needChangePassword(user.id()));
		data.put("watermark", securityPolicyService.isWatermarkEnabled());
		data.put("gisEnabled", gisModuleStatus.enabled());
		data.put("trackEnabled", trackModuleStatus.enabled());
		data.put("aiEnabled", aiModuleStatus.enabled());
		// 个人中心展示：邮箱明文（无脱敏注记列），手机号由 @ColumnMask 既有裁决（明文/脱敏/不可见）
		data.put("email", user.email());
		data.put("phone", user.phone());
		// 头像列经认证账号端口读取（微服务版不直连 sys_user）
		data.put("avatar", authAccountPort.findAvatarById(user.id()));
		// 租户套餐：非超管租户按套餐限定可用菜单（null 表示不限）
		data.put("menus", resolveTenantMenus(user.tenantId()));
		// 当前会话租户信息（支持超管切换租户 / 查看全部视图）
		String activeTenantId = TenantContext.current();
		boolean tenantViewAll = activeTenantId == null && TenantContext.isPlatformSuperAdmin();
		String effectiveTenantId = activeTenantId != null ? activeTenantId : user.tenantId();
		data.put("tenantId", effectiveTenantId);
		data.put("tenantName", resolveTenantName(effectiveTenantId));
		data.put("tenantViewAll", tenantViewAll);
		return R.data(data);
	}

	private String resolveTenantName(String tenantId) {
		if (tenantId == null || tenantId.isBlank()) {
			return null;
		}
		com.mugsun.boot.tenant.spi.TenantSnapshot tenant = tenantValidator.loadTenant(tenantId);
		if (tenant != null && tenant.tenantName() != null && !tenant.tenantName().isBlank()) {
			return tenant.tenantName().trim();
		}
		return null;
	}

	/** 解析当前租户套餐允许的菜单标识；超管租户或未绑套餐返回 null（不限功能） */
	private List<String> resolveTenantMenus(String tenantId) {
		if (tenantId == null || TenantConstants.DEFAULT_TENANT_ID.equals(tenantId)) {
			return null;
		}
		com.mugsun.boot.tenant.spi.TenantSnapshot tenant = tenantValidator.loadTenant(tenantId);
		if (tenant == null || tenant.packageId() == null) {
			return null;
		}
		java.util.Set<String> keys = tenantValidator.loadPackageKeys(tenant.packageId());
		// 已绑套餐但停用/不存在（null）或空菜单：返回空名单（登录后无菜单），不再当不限放行全部菜单
		if (keys == null || keys.isEmpty()) {
			return java.util.List.of();
		}
		return new java.util.ArrayList<>(keys);
	}

	/** 个人中心：修改昵称 */
	@PostMapping("/update-info")
	@SaCheckLogin
	public R<Void> updateInfo(@RequestBody(required = false) UpdateInfoDTO dto) {
		String nickname = dto == null || dto.nickname() == null ? "" : dto.nickname().trim();
		if (nickname.isEmpty()) {
			throw new ServiceException("请填写昵称");
		}
		if (nickname.length() > 64) {
			throw new ServiceException("昵称请控制在 64 个字以内");
		}
		if (!authAccountPort.updateNickname(StpUtil.getLoginIdAsLong(), nickname)) {
			throw new ServiceException("用户不存在。请刷新页面后再修改");
		}
		return R.success("修改成功");
	}

	/**
	 * 个人中心：更新头像。只允许指向本人上传、本租户、public 的附件（按 sys_attach 校验 create_user/tenant/access），
	 * 外链拒绝；落库经 BizTables.of("sys_user") 带 schema。推荐直接用 /auth/avatar/upload（上传即更新）。
	 */
	@PostMapping("/update-avatar")
	@SaCheckLogin
	public R<Void> updateAvatar(@RequestBody UpdateAvatarDTO dto) {
		avatarBinder.bind(dto.avatar(), StpUtil.getLoginIdAsLong(), TenantContext.current());
		return R.success("头像已更新");
	}

	/** 个人中心：修改密码（校验原密码）；改密成功踢全部在线端，强制重新登录 */
	@PostMapping("/update-password")
	@SaCheckLogin
	@org.springframework.transaction.annotation.Transactional(rollbackFor = Exception.class)
	public R<Void> updatePassword(@RequestBody UpdatePasswordDTO dto) {
		AuthAccount user = authAccountPort.findById(StpUtil.getLoginIdAsLong());
		// 传输密码 SM2 解密（国密开关开启时），解密失败归一为参数无效
		String oldPassword = decodePasswordNormalized(dto.oldPassword());
		String newPassword = decodePasswordNormalized(dto.newPassword());
		if (user == null || !passwordEncoder.matches(oldPassword, user.password())) {
			throw new ServiceException("原密码错误，请核对后重新修改");
		}
		// 等保：复杂度校验 + 历史密码防重
		securityPolicyService.validateComplexity(newPassword);
		securityPolicyService.checkHistory(user.id(), newPassword);
		String encoded = passwordEncoder.encode(newPassword);
		authAccountPort.updatePassword(user.id(), encoded, 0);
		securityPolicyService.logPassword(user.id(), encoded);
		try {
			StpUtil.getSession().set(AuthConstants.MUST_CHANGE_PASSWORD_SESSION_KEY, false);
		} catch (Exception ignore) {
			// 会话可能已失效，kickout 仍会清掉
		}
		// 改密即全端下线（旧密码签发的会话一律作废）
		StpUtil.kickout(user.id());
		return R.success("密码修改成功，请重新登录");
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
			ClientConstants.DEFAULT_CLIENT_ID, request);
		return R.success("账号已注销");
	}

	/** 改昵称参数 */
	public record UpdateInfoDTO(String nickname) {
	}

	/** 改密参数 */
	public record UpdatePasswordDTO(String oldPassword, String newPassword) {
	}

	/** 忘记密码发码参数（行为验证码防爆破；tenantId 留空为平台租户） */
	public record ForgetCodeDTO(String username, String tenantId, String captchaToken) {
	}

	/** 忘记密码重置参数（新密码 SM2 传输） */
	public record ForgetResetDTO(String username, String tenantId, String code, String newPassword) {
	}

	/** 更新头像参数（附件体系公开区 URL） */
	public record UpdateAvatarDTO(String avatar) {
	}
}
