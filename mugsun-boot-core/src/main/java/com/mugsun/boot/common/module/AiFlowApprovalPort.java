package com.mugsun.boot.common.module;

import java.util.Map;

/**
 * 审批流 AI 预审节点调用端口：单体版由 AI 模块本地实现，微服务版由审批流服务经内部接口转给 AI 服务。
 */
public interface AiFlowApprovalPort {

	/**
	 * 执行指定 AI 应用以完成预审。
	 *
	 * @param aiFlowId    AI 应用编号
	 * @param tenantId    流程实例所属租户编号（显式传递，禁止依赖环境上下文）
	 * @param initiatorId 流程发起人编号
	 * @param input       经节点 inputMap 白名单筛选后的输入参数
	 * @param timeoutMs   节点执行超时上限（毫秒）
	 * @return 执行结果（成功时携带 runId 与输出变量；失败时携带错误码与提示语）
	 */
	RunResult execute(Long aiFlowId, String tenantId, Long initiatorId, Map<String, Object> input, long timeoutMs);

	/** AI 预审执行结果 */
	record RunResult(
		boolean ok,
		Long runId,
		String errorCode,
		String errorMsg,
		Map<String, Object> vars
	) {

		public static RunResult success(Long runId, Map<String, Object> vars) {
			return new RunResult(true, runId, null, null, vars == null ? Map.of() : vars);
		}

		public static RunResult failure(Long runId, String errorCode, String errorMsg) {
			return new RunResult(false, runId, errorCode, errorMsg, Map.of());
		}
	}
}
