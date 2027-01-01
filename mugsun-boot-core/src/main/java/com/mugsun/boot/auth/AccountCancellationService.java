package com.mugsun.boot.auth;

import com.mugsun.boot.common.tx.AfterCommit;

import cn.dev33.satoken.stp.StpUtil;
import cn.hutool.core.util.IdUtil;
import com.mugsun.boot.auth.spi.AuthAccount;
import com.mugsun.boot.auth.spi.AuthAccountPort;
import com.mugsun.boot.common.constant.RoleConstants;
import com.mugsun.boot.common.sms.SmsGateway;
import com.mugsun.boot.security.SecurityPolicyService;
import com.mugsun.boot.security.spi.PermissionLookupPort;
import com.mugsun.boot.system.service.SocialService;
import com.mugsun.boot.websocket.WsMessageSender;
import com.mugsun.core.tool.exception.ServiceException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;

/**
 * PIPL 合规自助注销内核（{@code POST /app/auth/account/delete} 与 {@code POST /auth/account/delete} 共用）：
 * <ul>
 *   <li>仅注销当前登录本人（{@code StpUtil.getLoginIdAsLong()}），绝不接收前端 {@code userId}；</li>
 *   <li>禁止超级管理员（{@code admin} / {@code RoleConstants.ADMIN}）与演示只读环境误注销；</li>
 *   <li>支持可选或强制二次身份验证（SM2 解密口令或短信验证码）；</li>
 *   <li>事务性不可逆匿名化（释放原 username/phone 唯一索引，清空 PII，重置高熵随机密码，保留 id 维持审计外键），并物理删除 {@code sys_user_oauth} 全部绑定；</li>
 *   <li>关闭全端 WebSocket 连接并立即全端 {@code kickout}，记录脱敏审计日志。</li>
 * </ul>
 */
@Service
public class AccountCancellationService {

	private static final Logger log = LoggerFactory.getLogger(AccountCancellationService.class);
	private static final int MAX_REASON_LEN = 200;
	private static final int MAX_USERNAME_LEN = 64;

	private final AccountDeleteProperties props;
	private final AuthAccountPort authAccountPort;
	private final PermissionLookupPort permissionLookupPort;
	private final SocialService socialService;
	private final PasswordEncoder passwordEncoder;
	private final SecurityPolicyService securityPolicyService;
	private final AuthLoginService authLoginService;
	private final SmsGateway smsService;
	private final WsMessageSender wsMessageSender;
	private final boolean demoMode;
	private final TransactionTemplate txTemplate;

	@Autowired
	public AccountCancellationService(AccountDeleteProperties props,
									  AuthAccountPort authAccountPort,
									  PermissionLookupPort permissionLookupPort,
									  SocialService socialService,
									  PasswordEncoder passwordEncoder,
									  SecurityPolicyService securityPolicyService,
									  AuthLoginService authLoginService,
									  SmsGateway smsService,
									  WsMessageSender wsMessageSender,
									  @Value("${mugsun.demo.enabled:false}") boolean demoMode,
									  ObjectProvider<PlatformTransactionManager> txManagerProvider) {
		this(props, authAccountPort, permissionLookupPort, socialService, passwordEncoder,
			securityPolicyService, authLoginService, smsService, wsMessageSender, demoMode,
			txManagerProvider == null ? null : txManagerProvider.getIfAvailable());
	}

	public AccountCancellationService(AccountDeleteProperties props,
									  AuthAccountPort authAccountPort,
									  PermissionLookupPort permissionLookupPort,
									  SocialService socialService,
									  PasswordEncoder passwordEncoder,
									  SecurityPolicyService securityPolicyService,
									  AuthLoginService authLoginService,
									  SmsGateway smsService,
									  WsMessageSender wsMessageSender,
									  boolean demoMode) {
		this(props, authAccountPort, permissionLookupPort, socialService, passwordEncoder,
			securityPolicyService, authLoginService, smsService, wsMessageSender, demoMode,
			(PlatformTransactionManager) null);
	}

	public AccountCancellationService(AccountDeleteProperties props,
									  AuthAccountPort authAccountPort,
									  PermissionLookupPort permissionLookupPort,
									  SocialService socialService,
									  PasswordEncoder passwordEncoder,
									  SecurityPolicyService securityPolicyService,
									  AuthLoginService authLoginService,
									  SmsGateway smsService,
									  WsMessageSender wsMessageSender,
									  boolean demoMode,
									  PlatformTransactionManager txManager) {
		this.props = props;
		this.authAccountPort = authAccountPort;
		this.permissionLookupPort = permissionLookupPort;
		this.socialService = socialService;
		this.passwordEncoder = passwordEncoder;
		this.securityPolicyService = securityPolicyService;
		this.authLoginService = authLoginService;
		this.smsService = smsService;
		this.wsMessageSender = wsMessageSender;
		this.demoMode = demoMode;
		this.txTemplate = txManager == null ? null : new TransactionTemplate(txManager);
	}

	/**
	 * 注销当前登录用户本人账号。
	 * DB 匿名化与三方解绑经 {@link TransactionTemplate} 事务提交成功后，再执行全端踢下线与审计落盘，
	 * 避免事务提交失败回滚却误踢在线用户。
	 */
	public void cancelCurrentUser(String reason, String passwordCipher, String smsCode,
								  String clientId, HttpServletRequest request) {
		if (demoMode) {
			throw new ServiceException("演示环境不允许注销账号");
		}
		if (!props.isEnabled()) {
			throw new ServiceException("当前系统未开放自助注销功能，请联系管理员");
		}
		long userId = currentLoginId();
		AuthAccount user = authAccountPort.findById(userId);
		if (user == null) {
			throw new ServiceException("账号不存在或已注销");
		}
		assertNotProtectedAdmin(userId, user);
		verifyIdentityIfNeeded(user, passwordCipher, smsCode);
		log.debug("Account cancellation stage=identity-checked tenantId={} smsVerified={}",
			user.tenantId(), smsCode != null && !smsCode.isBlank());

		String anonymizedUsername = buildAnonymizedUsername(userId, Instant.now().getEpochSecond());
		String encodedRandomPassword = passwordEncoder.encode(
			securityPolicyService.generateOneTimePassword() + IdUtil.simpleUUID());

		executeCancelTransaction(userId, anonymizedUsername, encodedRandomPassword);

		// DB 事务提交成功后，再关闭全端 WebSocket 连接并立即踢出全部在线会话
		AfterCommit.execute(() -> terminateSessions(userId));

		// 记录脱敏审计日志（只记匿名化标识与截断后的原因，绝不落明文手机号/密码）
		String safeReason = sanitizeReason(reason);
		String logMsg = safeReason.isEmpty() ? "账号自助注销" : "账号自助注销：" + safeReason;
		authLoginService.saveLoginLog(anonymizedUsername, request, clientId, user.tenantId(), 1, logMsg, "account_delete");
		log.info("用户已自助注销 userId={} tenantId={} anonymized={}", userId, user.tenantId(), anonymizedUsername);
	}

	private void executeCancelTransaction(long userId, String anonymizedUsername, String encodedRandomPassword) {
		Runnable dbWork = () -> {
			boolean cancelled = authAccountPort.cancelAccount(userId, anonymizedUsername, encodedRandomPassword);
			if (!cancelled) {
				throw new ServiceException("账号不存在或已注销");
			}
			// 物理删除该用户全部三方绑定（释放 source+open_id，原微信再登录即全新账号）
			socialService.purgeAllOauthBindings(userId);
		};
		if (txTemplate == null) {
			dbWork.run();
			return;
		}
		txTemplate.executeWithoutResult(status -> dbWork.run());
	}

	private void assertNotProtectedAdmin(long userId, AuthAccount user) {
		if (RoleConstants.ADMIN.equalsIgnoreCase(user.username())) {
			throw new ServiceException("管理员账号不允许自助注销，请先移交权限或联系平台管理员");
		}
		List<String> roles = permissionLookupPort.findRoles(userId);
		if (roles != null && roles.stream().anyMatch(r -> RoleConstants.ADMIN.equalsIgnoreCase(r))) {
			throw new ServiceException("管理员账号不允许自助注销，请先移交权限或联系平台管理员");
		}
	}

	private void verifyIdentityIfNeeded(AuthAccount user, String passwordCipher, String smsCode) {
		boolean hasPassword = passwordCipher != null && !passwordCipher.isBlank();
		boolean hasSms = smsCode != null && !smsCode.isBlank();
		if (props.isRequireVerify() && !hasPassword && !hasSms) {
			throw new ServiceException("注销账号前请先输入密码或短信验证码完成身份确认");
		}
		if (hasPassword) {
			String rawPassword = authLoginService.decodePasswordNormalized(passwordCipher);
			if (rawPassword == null || !passwordEncoder.matches(rawPassword, user.password())) {
				throw new ServiceException("原密码错误。请核对当前密码后再试");
			}
		}
		if (hasSms) {
			String boundPhone = SmsGateway.normalizePhone(user.phone());
			if (boundPhone == null
				|| !smsService.verifyCode(boundPhone, smsCode.trim(), SmsGateway.PURPOSE_CANCEL)) {
				throw new ServiceException("短信验证码错误或已过期，请重新获取");
			}
		}
	}

	private void terminateSessions(long userId) {
		List<String> tokens = activeTokens(userId);
		if (tokens != null) {
			for (String token : tokens) {
				if (token == null || token.isBlank()) {
					continue;
				}
				try {
					wsMessageSender.closeUser(userId, token, "账号已注销");
				} catch (Exception e) {
					log.warn("注销时关闭 WebSocket 失败 userId={} error={}", userId, e.getClass().getSimpleName());
				}
			}
		}
		try {
			wsMessageSender.closeUser(userId, null, "账号已注销");
		} finally {
			kickoutAll(userId);
		}
	}

	static String buildAnonymizedUsername(long userId, long epochSeconds) {
		String raw = "del_" + userId + "_" + epochSeconds;
		return raw.length() > MAX_USERNAME_LEN ? raw.substring(0, MAX_USERNAME_LEN) : raw;
	}

	static String sanitizeReason(String reason) {
		if (reason == null || reason.isBlank()) {
			return "";
		}
		String trimmed = reason.trim().replaceAll("[\\r\\n]+", " ");
		return trimmed.length() > MAX_REASON_LEN ? trimmed.substring(0, MAX_REASON_LEN) : trimmed;
	}

	protected long currentLoginId() {
		return StpUtil.getLoginIdAsLong();
	}

	protected List<String> activeTokens(long userId) {
		return StpUtil.getTokenValueListByLoginId(userId);
	}

	protected void kickoutAll(long userId) {
		StpUtil.kickout(userId);
	}
}
