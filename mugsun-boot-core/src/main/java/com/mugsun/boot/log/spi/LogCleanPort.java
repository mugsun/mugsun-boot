package com.mugsun.boot.log.spi;

import java.util.Map;

/**
 * 日志保留期清理端口：单体版直连本地库清理并写截断锚点，微服务版由定时任务服务委托给日志服务执行。
 */
@FunctionalInterface
public interface LogCleanPort {

	/**
	 * 清理超保留期的访问、错误与操作日志，返回各表删除条数（键：{@code apiLog}、{@code errorLog}、{@code operLog}）。
	 */
	Map<String, Integer> cleanExpired(int apiErrorRetentionDays, int operRetentionDays);
}
