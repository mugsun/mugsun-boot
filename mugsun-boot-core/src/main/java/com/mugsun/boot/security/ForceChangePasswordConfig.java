package com.mugsun.boot.security;

import com.mugsun.boot.security.spi.PasswordPolicyPort;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 首次登录强制改密守卫：全局注册（登录判定之后），在租户守卫之前即可。
 */
@Configuration
public class ForceChangePasswordConfig implements WebMvcConfigurer {

	private final PasswordPolicyPort passwordPolicyPort;

	public ForceChangePasswordConfig(PasswordPolicyPort passwordPolicyPort) {
		this.passwordPolicyPort = passwordPolicyPort;
	}

	@Override
	public void addInterceptors(InterceptorRegistry registry) {
		registry.addInterceptor(new ForceChangePasswordInterceptor(passwordPolicyPort))
			.addPathPatterns("/**")
			.order(Ordered.HIGHEST_PRECEDENCE + 5);
	}
}
