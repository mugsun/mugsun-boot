package com.mugsun.boot.auth;

import org.springframework.data.redis.core.script.DefaultRedisScript;
import java.util.List;

import cn.hutool.core.util.IdUtil;
import com.mugsun.boot.mail.spi.MailSendPort;
import com.mugsun.boot.security.SecurityPolicyService;
import com.mugsun.core.tool.exception.ServiceException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Map;

/**
 * 双因子登录：密码校验通过后下发二次验证码（邮箱/短信，通道未配置/异常即显式报错），二次校验通过才发 token。
 */
@Service
public class TwoFactorService {

	@org.springframework.beans.factory.annotation.Value("${mugsun.demo.enabled:false}")
	private boolean demoMode;

	private static final Logger log = LoggerFactory.getLogger(TwoFactorService.class);
	private static final String KEY = "mugsun:2fa:";
	private static final String TOTP_MARKER = "TOTP";
	private static final long EXPIRE_MIN = 5;
	/** 错码上限：超限即烧毁挑战（6 位码 5 分钟窗口防在线爆破） */
	private static final int MAX_ATTEMPTS = 5;
	private static final int VERIFY_LEASE_SECONDS = 15;

	// ACTIVE 为 uid:code:attempts，VERIFYING 追加持有人与 Redis 到期秒数。用户 ID 始终按字符串传递。
	private static final DefaultRedisScript<String> VERIFY = new DefaultRedisScript<>("""
		local raw = redis.call('GET', KEYS[1])
		if not raw then return 'expired' end
		local uid, code, count, rest = string.match(raw, '^(%d+):([^:]+):(%d+)(.*)$')
		if not uid then return 'expired' end
		local function failed()
		    local attempts = tonumber(count) + 1
		    if attempts >= tonumber(ARGV[4]) then
		        redis.call('DEL', KEYS[1])
		        return 'limit'
		    end
		    redis.call('SET', KEYS[1], uid .. ':' .. code .. ':' .. attempts, 'KEEPTTL')
		    return 'wrong'
		end
		if code == 'TOTP' then
		    local now = tonumber(redis.call('TIME')[1])
		    local owner, untilSec = string.match(rest, '^:([^:]+):(%d+)$')
		    if ARGV[1] == 'begin' then
		        if owner and tonumber(untilSec) > now then return 'busy' end
		        local state = uid .. ':' .. code .. ':' .. count .. ':' .. ARGV[3] .. ':' .. (now + tonumber(ARGV[5]))
		        redis.call('SET', KEYS[1], state, 'KEEPTTL')
		        return 'verify:' .. uid
		    end
		    if owner ~= ARGV[3] or tonumber(untilSec) <= now then return 'expired' end
		    if ARGV[1] ~= 'success' then return failed() end
		elseif ARGV[1] ~= 'begin' then
		    return 'expired'
		elseif code ~= ARGV[2] then
		    return failed()
		end
		redis.call('DEL', KEYS[1])
		return 'ok:' .. uid
		""", String.class);

	private final StringRedisTemplate redis;
	private final SecurityPolicyService policy;
	private final MailSendPort mailService;
	private final com.mugsun.boot.common.sms.SmsGateway smsService;
	private final TotpService totpService;
	private final SecureRandom random = new SecureRandom();

	@Value("${mugsun.captcha.show-code:false}")
	private boolean showCode;

	public TwoFactorService(StringRedisTemplate redis, SecurityPolicyService policy, MailSendPort mailService,
							com.mugsun.boot.common.sms.SmsGateway smsService) {
		this(redis, policy, mailService, smsService, (TotpService) null);
	}

	@Autowired
	public TwoFactorService(StringRedisTemplate redis, SecurityPolicyService policy, MailSendPort mailService,
							com.mugsun.boot.common.sms.SmsGateway smsService, ObjectProvider<TotpService> totpProvider) {
		this(redis, policy, mailService, smsService, totpProvider == null ? null : totpProvider.getIfAvailable());
	}

	TwoFactorService(StringRedisTemplate redis, SecurityPolicyService policy, MailSendPort mailService,
					 com.mugsun.boot.common.sms.SmsGateway smsService, TotpService totpService) {
		this.redis = redis;
		this.policy = policy;
		this.mailService = mailService;
		this.smsService = smsService;
		this.totpService = totpService;
	}

	public boolean isEnabled() {
		// 只读演示模式：双因子关闭，避免每次登录向公开演示账号的手机/邮箱发码
		if (demoMode) {
			return false;
		}
		return policy.isTwoFactorEnabled();
	}

	/** 对指定用户是否需要二次验证（全局开启或该用户主动启用了个人 TOTP） */
	public boolean isRequiredForUser(Long userId) {
		if (demoMode) {
			return false;
		}
		if (policy.isTwoFactorEnabled()) {
			return true;
		}
		return totpService != null && totpService.isTotpEnabled(userId);
	}

	/** 生成二次验证挑战存 Redis：用户已启用 TOTP 时签发 TOTP 挑战，否则按全局渠道下发短信/邮件验证码 */
	public String[] challenge(Long userId, String contact) {
		String token = IdUtil.simpleUUID();
		if (totpService != null && totpService.isTotpEnabled(userId)) {
			redis.opsForValue().set(KEY + token, userId + ":" + TOTP_MARKER + ":0", Duration.ofMinutes(EXPIRE_MIN));
			return new String[]{token, null, "totp"};
		}
		String code = String.valueOf(100000 + random.nextInt(900000));
		redis.opsForValue().set(KEY + token, userId + ":" + code + ":0", Duration.ofMinutes(EXPIRE_MIN));
		String channel = policy.getTwoFactorChannel();
		try {
			if ("sms".equals(channel)) {
				if (contact == null || contact.isBlank()) {
					throw new ServiceException("该账号未绑定手机号，无法下发双因子短信");
				}
				smsService.sendText(contact, "您的登录验证码是 " + code + "，5 分钟内有效");
			} else {
				if (contact == null || contact.isBlank()) {
					throw new ServiceException("该账号未绑定邮箱，无法下发双因子邮件");
				}
				mailService.sendByTemplate(contact, "login_2fa", Map.of("code", code));
			}
		} catch (ServiceException e) {
			// 通道显式降级错误（未配置/通道异常）如实上抛，仍烧毁挑战（防悬空验证码）
			redis.delete(KEY + token);
			throw e;
		} catch (Exception e) {
			// 非预期异常归一报错（勿降级日志暗送验证码，防全员锁死+日志泄码）
			redis.delete(KEY + token);
			throw new ServiceException("双因子验证码下发失败，请重试");
		}
		return new String[]{token, showCode ? code : null, channel};
	}

	/** 校验二次验证码（支持 TOTP/恢复码与短信/邮件一次性码），返回 userId；错码累计达上限即烧毁挑战 */
	public Long verify(String token, String code) {
		if (token == null || token.isBlank() || code == null || code.isBlank()) {
			throw new ServiceException("请输入验证码。请填上后再继续");
		}
		String owner = IdUtil.simpleUUID();
		String result = transition(token, "begin", code, owner);
		if (result != null && result.startsWith("verify:")) {
			long uid = Long.parseLong(result.substring(7));
			boolean matched;
			try {
				matched = totpService != null && totpService.verifyForLogin(uid, code);
			} catch (RuntimeException ex) {
				transition(token, "failure", "", owner);
				throw ex;
			}
			result = transition(token, matched ? "success" : "failure", "", owner);
		}
		if (result != null && result.startsWith("ok:")) {
			return Long.valueOf(result.substring(3));
		}
		if ("limit".equals(result)) {
			throw new ServiceException("错误次数过多，请重新登录");
		}
		if ("wrong".equals(result) || "busy".equals(result)) {
			throw new ServiceException("验证码错误，请核对后重新输入");
		}
		throw new ServiceException("验证码已过期，请重新登录");
	}

	private String transition(String token, String action, String code, String owner) {
		return redis.execute(VERIFY, List.of(KEY + token), action, code, owner,
			String.valueOf(MAX_ATTEMPTS), String.valueOf(VERIFY_LEASE_SECONDS));
	}
}
