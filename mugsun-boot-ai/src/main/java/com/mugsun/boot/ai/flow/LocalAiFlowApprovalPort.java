package com.mugsun.boot.ai.flow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mugsun.boot.ai.entity.AiApp;
import com.mugsun.boot.ai.mapper.AiAppMapper;
import com.mugsun.boot.common.module.AiFlowApprovalPort;
import com.mugsun.boot.tenant.TenantContext;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 审批流 AI 预审节点的本地实现：校验 AI 应用并在独立工作线程中携带租户与超时上限执行 AiFlow。
 */
@Component
public class LocalAiFlowApprovalPort implements AiFlowApprovalPort {

	private final ObjectMapper objectMapper;
	private final AiAppMapper appMapper;
	private final AiFlowExecutor flowExecutor;

	public LocalAiFlowApprovalPort(ObjectMapper objectMapper, AiAppMapper appMapper, AiFlowExecutor flowExecutor) {
		this.objectMapper = objectMapper;
		this.appMapper = appMapper;
		this.flowExecutor = flowExecutor;
	}

	@Override
	public RunResult execute(Long aiFlowId, String tenantId, Long initiatorId, Map<String, Object> input, long timeoutMs) {
		if (aiFlowId == null) {
			return RunResult.failure(null, AiApprovalConstants.ERR_APP_MISSING, "未绑定 AI 应用");
		}
		if (tenantId == null || tenantId.isBlank()) {
			return RunResult.failure(null, AiApprovalConstants.ERR_TENANT_DENIED, "租户为空，AI 预审没有运行");
		}
		AiApprovalAppGate.GateResult gate = AiApprovalAppGate.load(appMapper, objectMapper, aiFlowId, tenantId);
		if (!gate.ok()) {
			return RunResult.failure(null, gate.errorCode(), gate.errorMsg());
		}
		AiApp app = gate.app();
		long clamped = AiApprovalConstants.clampTimeoutMs(timeoutMs);
		Map<String, Object> safeInput = input == null ? Map.of() : input;
		Map<String, Object> result;
		try {
			result = executeWithTenantTimeout(
				tenantId, clamped, () -> flowExecutor.run(app, safeInput, initiatorId, tenantId));
		} catch (TimeoutException te) {
			return RunResult.failure(null, AiApprovalConstants.ERR_TIMEOUT, "AI 执行超时");
		} catch (Exception e) {
			return RunResult.failure(null, AiApprovalConstants.ERR_EXECUTE, trimMsg(e.getMessage()));
		}

		Object runIdObj = result.get("runId");
		Long runId = runIdObj instanceof Number n ? n.longValue() : parseLong(String.valueOf(runIdObj));
		String status = String.valueOf(result.getOrDefault("status", ""));
		if (!"success".equalsIgnoreCase(status)) {
			return RunResult.failure(runId, AiApprovalConstants.ERR_EXECUTE, trimMsg(String.valueOf(result.get("errorMsg"))));
		}

		@SuppressWarnings("unchecked")
		Map<String, Object> vars = result.get("vars") instanceof Map<?, ?> m
			? new HashMap<>((Map<String, Object>) m) : Map.of();
		return RunResult.success(runId, vars);
	}

	private static <T> T executeWithTenantTimeout(String tenantId, long timeoutMs, Callable<T> call) throws Exception {
		ExecutorService es = Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r, "ai-approval-exec");
			t.setDaemon(true);
			return t;
		});
		Future<T> f = es.submit(() -> TenantContext.execute(tenantId, () -> {
			try {
				return call.call();
			} catch (RuntimeException re) {
				throw re;
			} catch (Exception e) {
				throw new RuntimeException(e);
			}
		}));
		try {
			return f.get(Math.max(1L, timeoutMs), TimeUnit.MILLISECONDS);
		} catch (TimeoutException te) {
			f.cancel(true);
			throw te;
		} catch (ExecutionException ee) {
			Throwable c = ee.getCause() == null ? ee : ee.getCause();
			if (c instanceof RuntimeException re && re.getCause() instanceof Exception nested
				&& !(nested instanceof RuntimeException)) {
				throw nested;
			}
			if (c instanceof Exception ex) {
				throw ex;
			}
			throw new RuntimeException(c);
		} finally {
			es.shutdownNow();
		}
	}

	private static Long parseLong(String s) {
		if (s == null || s.isBlank()) {
			return null;
		}
		try {
			return Long.valueOf(s.trim());
		} catch (NumberFormatException e) {
			return null;
		}
	}

	private static String trimMsg(String m) {
		if (m == null) {
			return "";
		}
		String t = m.trim();
		return t.length() > 200 ? t.substring(0, 200) : t;
	}
}
