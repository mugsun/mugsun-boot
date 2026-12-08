package com.mugsun.boot.ratelimit;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.common.web.ClientIpResolver;
import com.mugsun.boot.common.web.DirectResponse;
import com.mugsun.boot.ratelimit.entity.SysRateLimit;
import com.mugsun.boot.ratelimit.service.RateLimitBucketEngine;
import com.mugsun.boot.ratelimit.service.RateLimitLogService;
import com.mugsun.boot.ratelimit.service.RateLimitRuleRegistry;
import com.mugsun.boot.tenant.TenantContext;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.util.UrlPathHelper;

import java.io.IOException;
import java.util.List;

/**
 * 动态限流拦截器：对命中规则的请求按维度（GLOBAL/IP/USER/TENANT）校验配额；
 * 超限时返回 HTTP 429 与 {@code Retry-After} 响应头，并异步记录限流触发日志。
 * <p>自保护：限流管理自身路径（{@code /system/rate-limit/**}）与健康检查永不限流，防止管理员误配锁死入口。
 */
public class RateLimitInterceptor implements HandlerInterceptor {

	private final RateLimitRuleRegistry registry;
	private final RateLimitBucketEngine bucketEngine;
	private final RateLimitLogService logService;

	public RateLimitInterceptor(RateLimitRuleRegistry registry,
								RateLimitBucketEngine bucketEngine,
								RateLimitLogService logService) {
		this.registry = registry;
		this.bucketEngine = bucketEngine;
		this.logService = logService;
	}

	@Override
	public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
		if (request.getDispatcherType() == DispatcherType.ASYNC || "OPTIONS".equalsIgnoreCase(request.getMethod())) {
			return true;
		}
		if (registry.activeCount() == 0) {
			return true;
		}
		String path = UrlPathHelper.defaultInstance.getLookupPathForRequest(request);
		if (isProtectedPath(path)) {
			return true;
		}
		List<SysRateLimit> matched = registry.match(request.getMethod(), path);
		if (matched.isEmpty()) {
			return true;
		}
		String clientIp = ClientIpResolver.clientIp(request);
		Long userId = currentUserId();
		String tenantId = currentTenantId(userId != null);

		for (SysRateLimit rule : matched) {
			String limitKey = resolveLimitKey(rule.getLimitType(), clientIp, userId, tenantId);
			RateLimitBucketEngine.ConsumeResult result = bucketEngine.tryConsume(rule, limitKey);
			if (!result.allowed()) {
				logService.recordHit(rule, path, request.getMethod(), limitKey,
					clientIp, userId, tenantId, request.getHeader("User-Agent"));
				response.setStatus(429);
				response.setHeader("Retry-After", String.valueOf(result.retryAfterSeconds()));
				response.setContentType("application/json;charset=UTF-8");
				response.getWriter().write("{\"code\":429,\"success\":false,\"msg\":\""
					+ DirectResponse.jsonMsg(request, "请求过于频繁，请稍后再试") + "\",\"data\":null}");
				return false;
			}
		}
		return true;
	}

	private static boolean isProtectedPath(String path) {
		if (path == null) {
			return true;
		}
		return path.equals("/system/rate-limit")
			|| path.startsWith("/system/rate-limit/")
			|| path.equals("/actuator/health")
			|| path.startsWith("/actuator/health/")
			|| path.equals("/error");
	}

	private static String resolveLimitKey(String limitType, String clientIp, Long userId, String tenantId) {
		String ip = (clientIp == null || clientIp.isBlank()) ? "-" : clientIp;
		if (limitType == null) {
			return "ip:" + ip;
		}
		return switch (limitType) {
			case RateLimitConstants.TYPE_GLOBAL -> "global";
			case RateLimitConstants.TYPE_USER -> userId != null ? "u:" + userId : "ip:" + ip;
			case RateLimitConstants.TYPE_TENANT -> (tenantId != null && !tenantId.isBlank()) ? "t:" + tenantId : "ip:" + ip;
			default -> "ip:" + ip;
		};
	}

	private static Long currentUserId() {
		try {
			if (StpUtil.isLogin()) {
				return StpUtil.getLoginIdAsLong();
			}
		} catch (RuntimeException ignored) {
			// 未登录或非数值登录 ID
		}
		return null;
	}

	private static String currentTenantId(boolean loggedIn) {
		if (!loggedIn) {
			return null;
		}
		try {
			return TenantContext.current();
		} catch (RuntimeException ignored) {
			return null;
		}
	}
}
