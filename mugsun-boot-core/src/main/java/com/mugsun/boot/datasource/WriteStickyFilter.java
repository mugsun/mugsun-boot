package com.mugsun.boot.datasource;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.tenant.TenantContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;

/**
 * RW-V3 写后即读主库粘滞过滤器（排在 Sa-Token 上下文之后、MVC 控制器之前）：
 * <ul>
 *   <li>当 {@code mugsun.datasource.read-replica.enabled=true} 且粘滞窗口开启（默认 2s）时生效，关闭时零开销直通；</li>
 *   <li>返回 2xx 的非幂等写请求（POST/PUT/PATCH/DELETE，排除登录/登出/验证码/日志埋点/健康检查）写入粘滞标记；</li>
 *   <li>紧随其后的 GET/HEAD 读请求若命中当前租户+用户的粘滞窗口，自动包裹 {@link ReadOnlyContext#forcePrimary} 强制走主库。</li>
 * </ul>
 */
@Component
@Order(-50)
public class WriteStickyFilter extends OncePerRequestFilter {

	private static final Set<String> WRITE_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");
	private static final Set<String> READ_METHODS = Set.of("GET", "HEAD");
	private static final List<String> EXCLUDED_WRITE_PREFIXES = List.of(
		"/auth/login", "/auth/logout", "/auth/captcha", "/auth/refresh",
		"/app/auth/login", "/app/auth/logout", "/app/captcha",
		"/track/collect", "/system/api-log", "/system/error-log",
		"/actuator", "/ping"
	);

	record Actor(String tenantId, String actorId) {
	}

	private final WriteStickyTracker tracker;
	private final ReadReplicaProperties properties;
	private final Supplier<Actor> actorResolver;

	@Autowired
	public WriteStickyFilter(ObjectProvider<WriteStickyTracker> trackerProvider,
							 ReadReplicaProperties properties) {
		this(trackerProvider == null ? null : trackerProvider.getIfAvailable(),
			properties, WriteStickyFilter::resolveCurrentActor);
	}

	WriteStickyFilter(WriteStickyTracker tracker, ReadReplicaProperties properties, Supplier<Actor> actorResolver) {
		this.tracker = tracker;
		this.properties = properties == null ? new ReadReplicaProperties() : properties;
		this.actorResolver = actorResolver == null ? WriteStickyFilter::resolveCurrentActor : actorResolver;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
		throws ServletException, IOException {
		if (tracker == null || !properties.isWriteStickyEffective()) {
			chain.doFilter(request, response);
			return;
		}
		String method = request.getMethod() == null ? "" : request.getMethod().toUpperCase(Locale.ROOT);
		if (READ_METHODS.contains(method)) {
			Actor actor = safeResolveActor();
			if (actor != null && actor.actorId() != null && tracker.isSticky(actor.tenantId(), actor.actorId())) {
				runForcePrimary(request, response, chain);
				return;
			}
			chain.doFilter(request, response);
			return;
		}
		if (WRITE_METHODS.contains(method) && !isExcludedWritePath(request)) {
			Actor beforeActor = safeResolveActor();
			chain.doFilter(request, response);
			int status = response.getStatus();
			if (status >= 200 && status < 300) {
				Actor actor = beforeActor != null && beforeActor.actorId() != null
					? beforeActor
					: safeResolveActor();
				if (actor != null && actor.actorId() != null) {
					tracker.markWrite(actor.tenantId(), actor.actorId());
				}
			}
			return;
		}
		chain.doFilter(request, response);
	}

	private void runForcePrimary(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
		throws ServletException, IOException {
		ServletException[] servletEx = new ServletException[1];
		IOException[] ioEx = new IOException[1];
		ReadOnlyContext.forcePrimary(() -> {
			try {
				chain.doFilter(request, response);
			} catch (ServletException e) {
				servletEx[0] = e;
			} catch (IOException e) {
				ioEx[0] = e;
			}
		});
		if (servletEx[0] != null) {
			throw servletEx[0];
		}
		if (ioEx[0] != null) {
			throw ioEx[0];
		}
	}

	private Actor safeResolveActor() {
		try {
			return actorResolver.get();
		} catch (RuntimeException ignored) {
			return null;
		}
	}

	private static Actor resolveCurrentActor() {
		try {
			Object loginId = StpUtil.getLoginIdDefaultNull();
			if (loginId == null) {
				return null;
			}
			return new Actor(TenantContext.current(), loginId.toString());
		} catch (Exception ignored) {
			return null;
		}
	}

	private static boolean isExcludedWritePath(HttpServletRequest request) {
		String uri = request.getRequestURI();
		if (uri == null) {
			return true;
		}
		String ctx = request.getContextPath();
		if (ctx != null && !ctx.isEmpty() && uri.startsWith(ctx)) {
			uri = uri.substring(ctx.length());
		}
		for (String prefix : EXCLUDED_WRITE_PREFIXES) {
			if (uri.equals(prefix) || uri.startsWith(prefix + "/")) {
				return true;
			}
		}
		return false;
	}
}
