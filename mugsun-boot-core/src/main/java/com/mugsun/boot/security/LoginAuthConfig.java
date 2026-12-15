package com.mugsun.boot.security;

import com.mugsun.boot.config.DeployProfiles;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 注册全局登录拦截器（#93）：早于强制改密守卫，覆盖 {@code /**}。
 * <p>生产判定在此算一次后注入拦截器：按生产对待时文档路径不进公开白名单（见 {@link LoginPublicPaths#isPublic(String, boolean)}）。
 */
@Configuration
public class LoginAuthConfig implements WebMvcConfigurer {

	/** 略早于 {@link ForceChangePasswordConfig}（HIGHEST+5），先判定登录 */
	public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 3;

	private final Environment environment;

	public LoginAuthConfig(Environment environment) {
		this.environment = environment;
	}

	@Override
	public void addInterceptors(InterceptorRegistry registry) {
		registry.addInterceptor(new LoginAuthInterceptor(DeployProfiles.isProduction(environment)))
			.addPathPatterns("/**")
			.order(ORDER);
	}
}
