package com.mugsun.boot.tenant;

import io.micrometer.context.ContextSnapshot;
import io.micrometer.context.ContextSnapshotFactory;
import org.slf4j.MDC;
import org.springframework.core.task.TaskDecorator;

import java.util.Map;

/**
 * 异步任务上下文透传：在提交线程（请求线程）捕获当前有效租户、SLF4J MDC（traceId/spanId）
 * 以及 Micrometer {@link ContextSnapshot}（Observation / OpenTelemetry Span 上下文），
 * 于工作线程（@Async/JDK 25 虚拟线程）恢复并在 finally 严格清理——
 * 杜绝虚拟线程复用导致的租户串号与分布式追踪链路断点。
 */
public class TenantTaskDecorator implements TaskDecorator {

	private static final ContextSnapshotFactory SNAPSHOT_FACTORY = ContextSnapshotFactory.builder().build();

	@Override
	public Runnable decorate(Runnable runnable) {
		String tenantId = TenantContext.current();
		Map<String, String> mdc = MDC.getCopyOfContextMap();
		ContextSnapshot snapshot = SNAPSHOT_FACTORY.captureAll();
		return () -> {
			String previousTenant = TenantContext.getRaw();
			Map<String, String> previousMdc = MDC.getCopyOfContextMap();
			try (ContextSnapshot.Scope ignored = snapshot.setThreadLocals()) {
				apply(tenantId, mdc);
				runnable.run();
			} finally {
				apply(previousTenant, previousMdc);
			}
		};
	}

	private static void apply(String tenant, Map<String, String> mdc) {
		if (tenant == null) {
			TenantContext.clear();
		} else {
			TenantContext.set(tenant);
		}
		if (mdc == null) {
			MDC.clear();
		} else {
			MDC.setContextMap(mdc);
		}
	}
}
