package com.mugsun.boot.security;

import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.auth.AuthTokenSessionService;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 全局登录守卫：对 {@link HandlerMethod} 默认 {@link StpUtil#checkLogin()}，
 * 仅 {@link LoginPublicPaths} 放行。
 * <p>路径先经 {@link RequestPathPolicy#path} 归一，与 Actuator 及 Spring 映射一致。
 * 非 HandlerMethod（静态资源映射、未落控制器的 404 等）不拦——避免匿名探未注册路径先收到 401、
 * 与 ModuleGate「未注册=404」口径冲突；{@code /file/**} 仍由 {@code LocalFileAccessFilter} 守卫。
 * 控制器上原有 {@code @SaCheckLogin} 保留作双保险；{@code @SaIgnore} 端点须同时列入白名单。
 */
public class LoginAuthInterceptor implements HandlerInterceptor {
	/** 是否按生产环境对待（由 {@link LoginAuthConfig} 以 {@code DeployProfiles.isProduction} 注入判定）：生产下文档路径不在公开白名单内 */
	private final boolean production;
	private final AuthTokenSessionService sessions;

	/** 非生产判定（保留无参构造供测试/旧调用点；正式注册走 {@link LoginAuthConfig} 的生产判定构造） */
	public LoginAuthInterceptor() {
		this(false);
	}

	public LoginAuthInterceptor(boolean production) {
		this(production, null);
	}

	public LoginAuthInterceptor(boolean production, AuthTokenSessionService sessions) {
		this.production = production;
		this.sessions = sessions;
	}

	@Override
	public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
		if (request.getDispatcherType() != DispatcherType.REQUEST) {
			return true;
		}
		if (!(handler instanceof HandlerMethod)) {
			return true;
		}
		// CORS 预检由 CorsFilter 处理；此处放行避免误拦
		if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
			return true;
		}
		String path = RequestPathPolicy.path(request);
		if (LoginPublicPaths.isPublic(request.getMethod(), path, production)) {
			return true;
		}
		StpUtil.checkLogin();
		if (sessions != null && sessions.logoutIfRetired(StpUtil.getTokenValue())) {
			throw NotLoginException.newInstance(StpUtil.getLoginType(), NotLoginException.INVALID_TOKEN,
				AuthTokenSessionService.EXPIRED_MESSAGE, null);
		}
		return true;
	}
}
