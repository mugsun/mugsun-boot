package com.mugsun.boot.common.resilience;

import com.mugsun.core.tool.exception.ServiceException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.github.resilience4j.micrometer.tagged.TaggedRetryMetrics;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import io.micrometer.core.instrument.MeterRegistry;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 外部调用韧性门面（Resilience4j CircuitBreaker + Retry）：
 * 统一保护大模型 HTTP（{@code ai-llm}）、短信网关（{@code sms}）、邮件 SMTP（{@code mail}）与对象存储探测
 * （{@code oss-probe}）等外呼通道，防止上游抖动或 5xx 拖垮 JDK 21 虚拟线程与数据库连接池。
 * 熔断器状态与调用计数自动导出至 Prometheus（{@code resilience4j_circuitbreaker_state}）及 Actuator Health。
 */
public class ExternalCallResilience {

	public static final String AI_LLM = "ai-llm";
	public static final String SMS = "sms";
	public static final String MAIL = "mail";
	public static final String OSS_PROBE = "oss-probe";

	private final CircuitBreakerRegistry circuitBreakerRegistry;
	private final RetryRegistry retryRegistry;

	public ExternalCallResilience() {
		this(defaultCircuitBreakerConfig(), defaultRetryConfig(), null);
	}

	public ExternalCallResilience(CircuitBreakerConfig cbConfig, RetryConfig retryConfig, MeterRegistry meterRegistry) {
		this.circuitBreakerRegistry = CircuitBreakerRegistry.of(cbConfig);
		this.retryRegistry = RetryRegistry.of(retryConfig);
		// 预先创建四个标准通道，确保启动后 Prometheus 与 /actuator/health 立即可观测
		for (String name : new String[]{AI_LLM, SMS, MAIL, OSS_PROBE}) {
			circuitBreakerRegistry.circuitBreaker(name);
			retryRegistry.retry(name);
		}
		if (meterRegistry != null) {
			TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(circuitBreakerRegistry).bindTo(meterRegistry);
			TaggedRetryMetrics.ofRetryRegistry(retryRegistry).bindTo(meterRegistry);
		}
	}

	public static CircuitBreakerConfig defaultCircuitBreakerConfig() {
		return CircuitBreakerConfig.custom()
			.slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
			.slidingWindowSize(10)
			.minimumNumberOfCalls(5)
			.failureRateThreshold(50f)
			.waitDurationInOpenState(Duration.ofSeconds(30))
			.permittedNumberOfCallsInHalfOpenState(2)
			.ignoreExceptions(IllegalArgumentException.class)
			.build();
	}

	public static RetryConfig defaultRetryConfig() {
		return RetryConfig.custom()
			.maxAttempts(3)
			.waitDuration(Duration.ofMillis(200))
			.ignoreExceptions(CallNotPermittedException.class, IllegalArgumentException.class)
			.build();
	}

	/** 带熔断与重试执行外部调用（外层重试瞬时故障，内层熔断器统计并在 OPEN 态快速失败） */
	public <T> T execute(String name, Supplier<T> action) {
		CircuitBreaker cb = circuitBreakerRegistry.circuitBreaker(name);
		Retry retry = retryRegistry.retry(name);
		Supplier<T> guarded = Retry.decorateSupplier(retry, CircuitBreaker.decorateSupplier(cb, action));
		try {
			return guarded.get();
		} catch (CallNotPermittedException e) {
			throw new ServiceException("外部服务当前不可用（熔断保护中），请稍后重试");
		}
	}

	public void executeVoid(String name, Runnable action) {
		execute(name, () -> {
			action.run();
			return null;
		});
	}

	public CircuitBreaker circuitBreaker(String name) {
		return circuitBreakerRegistry.circuitBreaker(name);
	}

	public Retry retry(String name) {
		return retryRegistry.retry(name);
	}

	/** 输出全部外部熔断器运行态快照（供 Actuator HealthIndicator 展示） */
	public Map<String, Object> healthDetails() {
		Map<String, Object> details = new LinkedHashMap<>();
		for (CircuitBreaker cb : circuitBreakerRegistry.getAllCircuitBreakers()) {
			CircuitBreaker.Metrics m = cb.getMetrics();
			Map<String, Object> entry = new LinkedHashMap<>();
			entry.put("state", cb.getState().name());
			entry.put("failureRate", m.getFailureRate());
			entry.put("bufferedCalls", m.getNumberOfBufferedCalls());
			entry.put("failedCalls", m.getNumberOfFailedCalls());
			entry.put("notPermittedCalls", m.getNumberOfNotPermittedCalls());
			details.put(cb.getName(), entry);
		}
		return details;
	}
}
