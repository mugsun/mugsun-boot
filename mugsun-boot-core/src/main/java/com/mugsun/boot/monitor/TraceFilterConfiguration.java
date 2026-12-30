package com.mugsun.boot.monitor;

import com.mugsun.boot.common.module.ConditionalOnModuleSwitch;
import com.mugsun.core.trace.TraceResolver;
import com.mugsun.core.trace.web.TraceServletFilter;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 把 core starter-trace 的 {@link TraceServletFilter} 明确排到 {@code -200}（与原 boot 版 TraceIdFilter 同一位）。
 *
 * <p>为什么需要这里再登记一次：starter 的自动配置只把过滤器注册成普通 Filter Bean，
 * 类上没有 {@code @Order}、也没有用 {@code FilterRegistrationBean} 设序，容器会把它排到最后。
 * 那样 {@link ApiLogFilter}（{@code -90}）记录访问日志时，链路过滤器已经把 MDC 恢复成原值，
 * {@code traceId} 取空、落库的日志行没有编号。由本应用侧定义同名 Bean 后 starter 的自动配置退让，
 * 再用登记 Bean 把顺序定死，行为与替换前一致。starter 上游修好（类上加 {@code @Order} 或改登记 Bean）后本类可删。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnModuleSwitch("mugsun.trace.enabled")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class TraceFilterConfiguration {

	/** 与 starter 自动配置同构造、同 Bean 名：这里定义后自动配置那边退让，只剩这一个实例 */
	@Bean
	@ConditionalOnMissingBean(TraceServletFilter.class)
	public TraceServletFilter mugsunTraceServletFilter(TraceResolver resolver,
			ObjectProvider<ObservationRegistry> registries) {
		return new TraceServletFilter(resolver, registries);
	}

	@Bean
	public FilterRegistrationBean<TraceServletFilter> mugsunTraceServletFilterRegistration(
			TraceServletFilter filter) {
		FilterRegistrationBean<TraceServletFilter> registration = new FilterRegistrationBean<>(filter);
		registration.setOrder(TraceServletFilter.ORDER);
		return registration;
	}
}
