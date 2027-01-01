package com.mugsun.boot.tenant;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TenantTaskDecoratorTest {

	private final TenantTaskDecorator decorator = new TenantTaskDecorator();

	@AfterEach
	void clear() {
		TenantContext.clear();
		MDC.clear();
	}

	@Test
	void nullCaptureClearsStaleWorkerStateThenRestoresIt() {
		clear();
		Runnable task = decorator.decorate(() -> {
			assertThat(TenantContext.current()).isNull();
			assertThat(MDC.get("traceId")).isNull();
			MDC.put("inside", "v1");
		});
		TenantContext.set("A");
		MDC.put("traceId", "worker");
		task.run();
		assertThat(TenantContext.current()).isEqualTo("A");
		assertThat(MDC.get("traceId")).isEqualTo("worker");
		assertThat(MDC.get("inside")).isNull();
	}

	@Test
	void taskExceptionRestoresExactWorkerScopeAndMdc() {
		TenantContext.set("B");
		MDC.put("traceId", "submitted");
		Runnable task = decorator.decorate(() -> {
			assertThat(TenantContext.current()).isEqualTo("B");
			assertThat(MDC.get("traceId")).isEqualTo("submitted");
			throw new IllegalStateException("v1");
		});
		TenantContext.set(TenantContext.ALL);
		MDC.put("traceId", "worker");
		assertThatThrownBy(task::run).isInstanceOf(IllegalStateException.class);
		assertThat(TenantContext.getRaw()).isEqualTo(TenantContext.ALL);
		assertThat(MDC.get("traceId")).isEqualTo("worker");
	}
}
