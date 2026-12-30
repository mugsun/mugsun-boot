package com.mugsun.boot.common.constant;

import java.util.List;
import java.util.Set;

/**
 * 全局可观测（G90）常量：链路追踪 / 访问日志 / 错误日志 / 指标端点 / 日志清理。
 */
public interface MonitorConstants {

	String TRACE_HEADER = "X-Trace-Id";
	String TRACE_MDC_KEY = "traceId";

	String PARAM_SAMPLE_RATE = "monitor.access-log.sample-rate";
	String PARAM_SLOW_MS = "monitor.access-log.slow-ms";
	String PARAM_RETENTION_DAYS = "monitor.log.retention-days";
	String PARAM_OPER_RETENTION_DAYS = "monitor.oper-log.retention-days";
	/** 保留期清理末条被删记录 id:record_hash，验签自锚点续起 */
	String PARAM_CHAIN_ANCHOR = "monitor.oper-log.chain-anchor";
	int DEFAULT_SAMPLE_RATE = 100;
	long DEFAULT_SLOW_MS = 1000L;
	int DEFAULT_RETENTION_DAYS = 30;
	/** 等保三级审计留存口径：180 天 */
	int DEFAULT_OPER_RETENTION_DAYS = 180;

	/** 访问日志排除路径前缀（/track 防埋点自埋点刷屏；/csp-report 原文含 token 仅由专用控制器清洗记录） */
	List<String> API_LOG_EXCLUDES = List.of(
		"/actuator", "/v3/api-docs", "/doc.html", "/swagger", "/warm-flow",
		"/ws", "/file", "/system/oss", "/system/file", "/favicon.ico", "/error", "/track",
		"/csp-report");

	/** 仅放行 health/info 探活契约，其余 /actuator/** 一律登录 + 监控权限码（fail-closed） */
	Set<String> ACTUATOR_PUBLIC = Set.of("/actuator/health", "/actuator/info");

	String PERM_API_LOG_LIST = "sys:api-log:list";
	String PERM_ERROR_LOG_LIST = "sys:error-log:list";
	String PERM_ERROR_LOG_HANDLE = "sys:error-log:handle";
	String PERM_ERROR_LOG_REMOVE = "sys:error-log:remove";
	String PERM_MONITOR_LIST = "sys:monitor:list";
	String PERM_DB_DOC = "sys:monitor:db-doc";

	int ERROR_STATUS_TODO = 0;
	int ERROR_STATUS_DONE = 1;
	int ERROR_STATUS_IGNORED = 2;

	String MASK = "***";
	int PARAMS_MAX_LEN = 2000;
	int ERROR_MSG_MAX_LEN = 500;
	int STACK_MAX_LEN = 8000;
	int UA_MAX_LEN = 500;

	long CLEAN_TICK_MS = 3600000L;
	long CLEAN_INTERVAL_MS = 86400000L;
	/** 交给 LockTemplate（自动叠加 mugsun: 前缀） */
	String CLEAN_LOCK_NAME = "monitor:log-clean-lock";
	/** PG 日志月度分区维护锁（自动叠加 mugsun: 前缀） */
	String PARTITION_LOCK_NAME = "monitor:log-partition-lock";

	String TERMINAL_EXTRA_IP = "loginIp";
	String TERMINAL_EXTRA_UA = "loginUa";
	String ERROR_SUMMARY_ATTR = "mugsun.error.summary";
}
