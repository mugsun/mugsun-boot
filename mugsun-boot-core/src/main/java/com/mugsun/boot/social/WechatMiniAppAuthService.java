package com.mugsun.boot.social;

import com.mugsun.boot.auth.AuthLoginService;
import com.mugsun.boot.auth.spi.AuthAccount;
import com.mugsun.boot.auth.spi.AuthAccountPort;
import com.mugsun.boot.captcha.CaptchaGate;
import com.mugsun.boot.client.spi.ClientPolicy;
import com.mugsun.boot.common.web.ClientIpResolver;
import com.mugsun.boot.security.SecurityPolicyService;
import com.mugsun.boot.system.entity.SysUserOauth;
import com.mugsun.boot.system.service.SocialService;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.boot.tenant.TenantValidator;
import com.mugsun.core.tool.exception.ServiceException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * 微信小程序一键登录服务（{@code source = "wechat_miniapp"}）：
 * <ol>
 *   <li>前置单 IP 短窗口防刷限流（保护付费 {@code getuserphonenumber} 接口）；</li>
 *   <li>先完成微信远程凭证交换（不占数据库连接），再入库解析/关联账号；</li>
 *   <li>按 {@code openid} → {@code unionid} 跨端贯通 → {@code (tenantId, phone)} 老用户自动绑定 → 可选自动建号四步收敛，杜绝同手机号裂变双账号；</li>
 *   <li>统一收口租户校验、停用校验、2FA 二次挑战与 App 端 {@link ClientPolicy} 发 token。</li>
 * </ol>
 */
@Service
public class WechatMiniAppAuthService {

	public static final String SOURCE = "wechat_miniapp";
	private static final String RL_IP_KEY_PREFIX = "mugsun:wechat:miniapp:rl:ip:";

	private final WechatMiniAppProperties props;
	private final WechatMiniAppClient wechatClient;
	private final SocialService socialService;
	private final AuthAccountPort authAccountPort;
	private final PasswordEncoder passwordEncoder;
	private final SecurityPolicyService securityPolicyService;
	private final TenantValidator tenantValidator;
	private final AuthLoginService authLoginService;
	private final StringRedisTemplate redis;
	private final TransactionTemplate txTemplate;

	private final SecureRandom secureRandom = new SecureRandom();
	private final ConcurrentHashMap<String, LocalWindow> localRateWindows = new ConcurrentHashMap<>();

	@Autowired
	public WechatMiniAppAuthService(WechatMiniAppProperties props,
									WechatMiniAppClient wechatClient,
									SocialService socialService,
									AuthAccountPort authAccountPort,
									PasswordEncoder passwordEncoder,
									SecurityPolicyService securityPolicyService,
									TenantValidator tenantValidator,
									AuthLoginService authLoginService,
									ObjectProvider<StringRedisTemplate> redisProvider,
									ObjectProvider<PlatformTransactionManager> txManagerProvider) {
		this(props, wechatClient, socialService, authAccountPort, passwordEncoder,
			securityPolicyService, tenantValidator, authLoginService,
			redisProvider == null ? null : redisProvider.getIfAvailable(),
			txManagerProvider == null ? null : txManagerProvider.getIfAvailable());
	}

	public WechatMiniAppAuthService(WechatMiniAppProperties props,
									WechatMiniAppClient wechatClient,
									SocialService socialService,
									AuthAccountPort authAccountPort,
									PasswordEncoder passwordEncoder,
									SecurityPolicyService securityPolicyService,
									TenantValidator tenantValidator,
									AuthLoginService authLoginService,
									StringRedisTemplate redis) {
		this(props, wechatClient, socialService, authAccountPort, passwordEncoder,
			securityPolicyService, tenantValidator, authLoginService, redis, null);
	}

	public WechatMiniAppAuthService(WechatMiniAppProperties props,
									WechatMiniAppClient wechatClient,
									SocialService socialService,
									AuthAccountPort authAccountPort,
									PasswordEncoder passwordEncoder,
									SecurityPolicyService securityPolicyService,
									TenantValidator tenantValidator,
									AuthLoginService authLoginService,
									StringRedisTemplate redis,
									PlatformTransactionManager txManager) {
		this.props = props;
		this.wechatClient = wechatClient;
		this.socialService = socialService;
		this.authAccountPort = authAccountPort;
		this.passwordEncoder = passwordEncoder;
		this.securityPolicyService = securityPolicyService;
		this.tenantValidator = tenantValidator;
		this.authLoginService = authLoginService;
		this.redis = redis;
		this.txTemplate = txManager == null ? null : new TransactionTemplate(txManager);
	}

	/**
	 * 微信小程序一键登录入口。
	 *
	 * @return {@code { token }} 或 {@code { twoFactorRequired: true, twoFactorToken, twoFactorCode? }}
	 */
	public Map<String, Object> login(String code, String phoneCode, String requestedTenant,
									 ClientPolicy client, HttpServletRequest request) {
		if (!props.isEnabled()) {
			throw new ServiceException("微信小程序登录未启用");
		}
		checkIpRateLimit(ClientIpResolver.clientIp(request));
		if (code == null || code.isBlank()) {
			throw new ServiceException("微信登录凭证不能为空");
		}
		boolean hasPhoneCode = phoneCode != null && !phoneCode.isBlank();
		if (props.isRequirePhone() && !hasPhoneCode) {
			throw new ServiceException("请先授权手机号后再登录");
		}
		String explicitTenant = (requestedTenant != null && !requestedTenant.isBlank()) ? requestedTenant.trim() : null;
		String tenantId = CaptchaGate.normalizeTenant(requestedTenant);
		// 先走微信外部 HTTP，不持有数据库事务连接
		WechatMiniAppClient.MiniAppSession session = wechatClient.code2Session(code);
		String phone = hasPhoneCode ? wechatClient.getPhoneNumber(phoneCode) : null;

		AuthAccount user;
		try {
			user = executeInTransaction(() -> resolveOrCreateAccount(session, phone, tenantId, explicitTenant));
		} catch (DuplicateKeyException dup) {
			// 并发双击首次登录撞唯一索引：原事务已回滚无孤儿 sys_user，回查已落库绑定幂等返回
			SysUserOauth existing = socialService.findOauthBinding(SOURCE, session.openId());
			if (existing == null) {
				throw new ServiceException("微信小程序登录并发冲突，请重试");
			}
			user = authAccountPort.findById(existing.getUserId());
			if (user == null) {
				throw new ServiceException("微信小程序登录并发冲突，请重试");
			}
			assertTenantMatches(user, explicitTenant);
		}

		String tenantInvalid = tenantValidator.validate(user.tenantId());
		if (tenantInvalid != null) {
			authLoginService.saveLoginLog(user.username(), request, client.clientId(), user.tenantId(), 0, tenantInvalid, SOURCE);
			throw new ServiceException(tenantInvalid);
		}
		authLoginService.assertUserLoginable(user, user.username(), request, client.clientId(), SOURCE);
		return authLoginService.completeLoginWithTwoFactor(user, client, request, SOURCE, "微信小程序登录成功");
	}

	/** 显式事务边界（规避同类自调用绕过 @Transactional 代理失效） */
	private AuthAccount executeInTransaction(Supplier<AuthAccount> action) {
		if (txTemplate == null) {
			return action.get();
		}
		return txTemplate.execute(status -> action.get());
	}

	/** 事务性解耦绑定与建号：openid → unionid 跨端贯通 → 手机号匹配老用户 → 自动建号 */
	private AuthAccount resolveOrCreateAccount(WechatMiniAppClient.MiniAppSession session,
											   String phone, String tenantId, String explicitTenant) {
		return TenantContext.ignore(() -> {
			AuthAccount user = null;
			// Step 1a: 按 (source="wechat_miniapp", open_id) 查绑定
			SysUserOauth bind = socialService.findOauthBinding(SOURCE, session.openId());
			if (bind != null) {
				user = authAccountPort.findById(bind.getUserId());
				if (user == null) {
					// 历史孤儿绑定（用户记录已不存在）：物理清理释放唯一键，避免后续匹配/建号永久冲突
					socialService.purgeOauthBinding(SOURCE, session.openId());
				} else {
					assertTenantMatches(user, explicitTenant);
					socialService.fillOauthUnionIdIfEmpty(bind, session.unionId());
				}
			}

			// Step 1b: open_id 未命中且 union_id 非空，按 union_id 跨端查找已绑定微信账号并补建 wechat_miniapp 映射
			if (user == null && session.unionId() != null) {
				SysUserOauth crossBind = socialService.findOauthByUnionId(session.unionId());
				if (crossBind != null) {
					AuthAccount existing = authAccountPort.findById(crossBind.getUserId());
					if (existing != null) {
						assertTenantMatches(existing, explicitTenant);
						socialService.insertOauthBinding(existing.id(), SOURCE, session.openId(), session.unionId());
						user = existing;
					}
				}
			}

			// Step 2: 手机号处理
			if (phone != null) {
				if (user != null) {
					// 已命中用户且尚无手机号：仅为空时安全回填，绝不覆盖已有不同手机号防劫持
					if (user.phone() == null || user.phone().isBlank()) {
						if (authAccountPort.bindPhoneIfEmpty(user.id(), phone)) {
							AuthAccount refreshed = authAccountPort.findById(user.id());
							if (refreshed != null) {
								user = refreshed;
							}
						}
					}
				} else {
					// 未命中 openid/unionid：优先按 (tenantId, phone) 关联平台已有老用户，避免同手机号裂变双账号
					AuthAccount byPhone = authAccountPort.findByTenantAndPhone(tenantId, phone);
					if (byPhone != null) {
						socialService.insertOauthBinding(byPhone.id(), SOURCE, session.openId(), session.unionId());
						user = byPhone;
					}
				}
			}

			// Step 3: 仍未命中 → 按 autoRegister 决定自动建号或拒绝
			if (user == null) {
				if (!props.isAutoRegister()) {
					throw new ServiceException("该微信账号尚未绑定平台用户，请先登录后再绑定");
				}
				String tenantInvalid = tenantValidator.validate(tenantId);
				if (tenantInvalid != null) {
					throw new ServiceException(tenantInvalid);
				}
				String username = generateUniqueUsername(tenantId);
				String suffix = username.substring(Math.max(0, username.length() - 6));
				String nickname = "微信用户" + suffix;
				String encodedPassword = passwordEncoder.encode(securityPolicyService.generateOneTimePassword());
				String roleCode = securityPolicyService.getRegisterRoleCode();
				Long userId = authAccountPort.registerUserWithRole(
					tenantId, username, nickname, encodedPassword, phone, roleCode);
				user = authAccountPort.findById(userId);
				if (user == null) {
					throw new ServiceException("微信小程序自动注册失败，请重试");
				}
				socialService.insertOauthBinding(user.id(), SOURCE, session.openId(), session.unionId());
			}
			return user;
		});
	}

	private static void assertTenantMatches(AuthAccount user, String explicitTenant) {
		if (explicitTenant != null && !explicitTenant.equals(user.tenantId())) {
			throw new ServiceException("该微信账号不属于当前租户，请核对租户后重试");
		}
	}

	private String generateUniqueUsername(String tenantId) {
		for (int i = 0; i < 5; i++) {
			byte[] bytes = new byte[6];
			secureRandom.nextBytes(bytes);
			String candidate = "wxma_" + HexFormat.of().formatHex(bytes);
			if (!authAccountPort.existsByTenantAndUsername(tenantId, candidate)) {
				return candidate;
			}
		}
		byte[] bytes = new byte[8];
		secureRandom.nextBytes(bytes);
		return "wxma_" + HexFormat.of().formatHex(bytes);
	}

	private void checkIpRateLimit(String ip) {
		String safeIp = (ip == null || ip.isBlank()) ? "unknown" : ip.trim();
		int limit = props.getIpRateLimitPerMinute();
		if (redis != null) {
			try {
				String key = RL_IP_KEY_PREFIX + safeIp;
				Long count = redis.opsForValue().increment(key);
				if (count != null && count == 1L) {
					redis.expire(key, Duration.ofSeconds(60));
				}
				if (count != null && count > limit) {
					throw new ServiceException("请求过于频繁，请稍后再试");
				}
				return;
			} catch (ServiceException e) {
				throw e;
			} catch (Exception ignored) {
				// Redis 临时异常回退本地窗口，不放开防刷
			}
		}
		long nowSec = System.currentTimeMillis() / 1000L;
		LocalWindow win = localRateWindows.compute(safeIp, (k, existing) -> {
			if (existing == null || nowSec - existing.windowStartSec >= 60L) {
				return new LocalWindow(nowSec);
			}
			return existing;
		});
		if (win.count.incrementAndGet() > limit) {
			throw new ServiceException("请求过于频繁，请稍后再试");
		}
		if (localRateWindows.size() > 4096) {
			localRateWindows.entrySet().removeIf(e -> nowSec - e.getValue().windowStartSec >= 60L);
		}
	}

	private static final class LocalWindow {
		final long windowStartSec;
		final AtomicInteger count = new AtomicInteger(0);

		LocalWindow(long windowStartSec) {
			this.windowStartSec = windowStartSec;
		}
	}
}
