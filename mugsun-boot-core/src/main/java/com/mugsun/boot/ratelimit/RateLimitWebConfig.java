package com.mugsun.boot.ratelimit;

import com.mugsun.boot.ratelimit.service.RateLimitBucketEngine;
import com.mugsun.boot.ratelimit.service.RateLimitLogService;
import com.mugsun.boot.ratelimit.service.RateLimitRuleRegistry;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 注册动态限流拦截器：排在登录与租户守卫之后（HIGHEST+15），既能覆盖公开登录接口，
 * 也能在已登录接口上拿到用户 ID 与租户 ID。
 */
@Configuration
public class RateLimitWebConfig implements WebMvcConfigurer {

	private final RateLimitRuleRegistry registry;
	private final RateLimitBucketEngine bucketEngine;
	private final RateLimitLogService logService;

	public RateLimitWebConfig(RateLimitRuleRegistry registry,
							  RateLimitBucketEngine bucketEngine,
							  RateLimitLogService logService) {
		this.registry = registry;
		this.bucketEngine = bucketEngine;
		this.logService = logService;
	}

	@Override
	public void addInterceptors(InterceptorRegistry registry) {
		registry.addInterceptor(new RateLimitInterceptor(this.registry, this.bucketEngine, this.logService))
			.addPathPatterns("/**")
			.order(Ordered.HIGHEST_PRECEDENCE + 15);
	}
}
