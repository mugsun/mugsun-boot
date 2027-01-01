package com.mugsun.boot.tenant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aop.interceptor.AsyncUncaughtExceptionHandler;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Role;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.scheduling.annotation.AsyncConfigurer;

import java.util.concurrent.Executor;

/**
 * @Async 执行器：JDK 25 虚拟线程 + 有界并发上限 + 租户上下文透传装饰器 + 显式未捕获异常处理器。
 * 防止虚拟线程突发尖峰打爆数据库连接池，并避免异步通知/审计日志异常被静默吞掉。
 */
@Configuration
@Role(BeanDefinition.ROLE_INFRASTRUCTURE)
public class AsyncConfig implements AsyncConfigurer {

	private static final Logger log = LoggerFactory.getLogger(AsyncConfig.class);

	/** 虚拟线程异步并发上限，避免无界扇出耗尽 HikariCP 连接池 */
	public static final int MAX_CONCURRENCY = 256;

	@Override
	public Executor getAsyncExecutor() {
		SimpleAsyncTaskExecutor executor = new SimpleAsyncTaskExecutor("mugsun-async-");
		executor.setVirtualThreads(true);
		executor.setConcurrencyLimit(MAX_CONCURRENCY);
		executor.setTaskDecorator(new TenantTaskDecorator());
		return executor;
	}

	@Override
	public AsyncUncaughtExceptionHandler getAsyncUncaughtExceptionHandler() {
		return (ex, method, params) -> log.error(
			"异步任务未捕获异常 method={}.{} tenant={} err={}",
			method.getDeclaringClass().getSimpleName(),
			method.getName(),
			TenantContext.current(),
			ex.getMessage(),
			ex
		);
	}
}
