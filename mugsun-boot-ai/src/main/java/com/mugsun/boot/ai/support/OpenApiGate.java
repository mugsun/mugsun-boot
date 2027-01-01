package com.mugsun.boot.ai.support;

import com.mugsun.boot.ai.AiConstants;
import com.mugsun.boot.ai.entity.AiSecret;
import com.mugsun.boot.common.web.ClientIpResolver;
import com.mugsun.boot.common.web.IpCidr;
import com.mugsun.core.tool.exception.ServiceException;
import jakarta.servlet.http.HttpServletRequest;

import com.mugsun.boot.ratelimit.RedisRateLimiter;
import org.springframework.stereotype.Component;

@Component
public final class OpenApiGate {
	private final RedisRateLimiter limiter;

	public OpenApiGate(RedisRateLimiter limiter) {
		this.limiter = limiter;
	}

	public void checkIpAndRate(AiSecret secret, HttpServletRequest request) {
		String ip = clientIp(request);
		checkAllowIps(secret.getAllowIps(), ip);
		checkRate(secret);
	}

	public static String clientIp(HttpServletRequest request) {
		return ClientIpResolver.clientIp(request);
	}

	static void checkAllowIps(String allowIps, String ip) {
		if (allowIps == null || allowIps.isBlank()) {
			return;
		}
		for (String p : allowIps.split("[,;\\s]+")) {
			if ("*".equals(p.trim())) {
				return;
			}
		}
		if (IpCidr.anyContains(IpCidr.parseList(allowIps), ip)) {
			return;
		}
		throw new ServiceException(AiConstants.MSG_OPENAPI_AUTH);
	}

	void checkRate(AiSecret secret) {
		Integer limit = secret.getRateLimit();
		if (limit != null && limit > 0 && !limiter.tryAcquire("openapi:" + secret.getId(), limit)) {
			throw new ServiceException("请求过于频繁，请稍后重试");
		}
	}
}
