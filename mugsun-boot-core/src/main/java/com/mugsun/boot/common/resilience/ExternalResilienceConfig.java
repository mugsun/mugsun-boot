package com.mugsun.boot.common.resilience;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 外部调用韧性装配：注册 {@link ExternalCallResilience} 并向 Actuator {@code /actuator/health} 暴露熔断器状态。
 */
@Configuration
public class ExternalResilienceConfig {

	@Bean
	public ExternalCallResilience externalCallResilience(ObjectProvider<MeterRegistry> meterRegistryProvider) {
		return new ExternalCallResilience(
			ExternalCallResilience.defaultCircuitBreakerConfig(),
			ExternalCallResilience.defaultRetryConfig(),
			meterRegistryProvider.getIfAvailable()
		);
	}

	@Bean("externalResilienceHealthIndicator")
	public HealthIndicator externalResilienceHealthIndicator(ExternalCallResilience resilience) {
		return () -> Health.up().withDetails(resilience.healthDetails()).build();
	}
}
