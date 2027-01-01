package com.mugsun.boot.tenant;

import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.exception.NotPermissionException;
import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.security.EndpointSecurityPolicies;
import com.mugsun.core.observability.ActuatorAccessChecker;
import com.mugsun.core.observability.ActuatorAccessDecision;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 租户守卫装配：注册请求级租户守卫拦截器（生命周期/一致性/套餐强制）与 Actuator 平台超管门控。
 */
@Configuration
public class TenantGuardConfig implements WebMvcConfigurer {

	private final TenantValidator validator;

	public TenantGuardConfig(TenantValidator validator) {
		this.validator = validator;
	}

	@Override
	public void addInterceptors(InterceptorRegistry registry) {
		registry.addInterceptor(new TenantGuardInterceptor(validator))
			.addPathPatterns(EndpointSecurityPolicies.GUARDED_PATHS)
			.order(Ordered.HIGHEST_PRECEDENCE + 10);
	}

	/**
	 * 覆盖内置 ActuatorAccessChecker：除登录和权限码外强制要求平台超管，
	 * 防止普通租户管理员持通配权限码（*）越权拉取全平台 /actuator/metrics 与 /actuator/prometheus。
	 */
	@Bean
	public ActuatorAccessChecker platformActuatorAccessChecker() {
		return (request, requiredPermission) -> {
			try {
				StpUtil.checkLogin();
			} catch (NotLoginException e) {
				return ActuatorAccessDecision.UNAUTHENTICATED;
			}
			if (!TenantContext.isPlatformSuperAdmin()) {
				return ActuatorAccessDecision.FORBIDDEN;
			}
			if (requiredPermission != null && !requiredPermission.isBlank()) {
				try {
					StpUtil.checkPermission(requiredPermission.trim());
				} catch (NotPermissionException e) {
					return ActuatorAccessDecision.FORBIDDEN;
				}
			}
			return ActuatorAccessDecision.ALLOW;
		};
	}
}
