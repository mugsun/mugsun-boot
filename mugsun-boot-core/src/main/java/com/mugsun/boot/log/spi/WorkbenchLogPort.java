package com.mugsun.boot.log.spi;

import java.util.List;
import java.util.Map;

/**
 * 工作台日志只读查询端口：近 7 天活跃趋势（登录/操作按日聚合）、当前用户上次登录记录与个人最近操作。
 * <p>单体版由 {@code LocalWorkbenchLogPort} 直查本库；微服务版可经内部接口委托 log 服务，保持零跨库 SQL。
 */
public interface WorkbenchLogPort {

	/**
	 * 近 7 天（含今日，共 7 个连续自然日，缺失日补 0）登录与操作日趋势。
	 * 每项包含 {@code date}（{@code YYYY-MM-DD}）、{@code loginCount}（long）、{@code operCount}（long）。
	 *
	 * @param tenantId 当前视图租户编号；{@code null} 表示平台超管全平台口径
	 */
	List<Map<String, Object>> activity7d(String tenantId);

	/** 按窗口查询连续自然日，旧版端口仍可提供默认周趋势。 */
	default List<Map<String, Object>> activity(String tenantId, int days) {
		return days == 7 ? activity7d(tenantId) : List.of();
	}

	static int normalizeDays(int days) {
		return days == 14 || days == 30 ? days : 7;
	}

	/**
	 * 当前登录用户的上次成功登录记录（按 id 倒序取最新 2 条：&ge;2 条取第 2 条，否则取第 1 条；无记录返回 null）。
	 * 包含 {@code loginTime}（{@code yyyy-MM-dd HH:mm:ss}）、{@code ip}、{@code loginLocation}、{@code browser}、{@code os}。
	 *
	 * @param username     当前用户登录账号
	 * @param userTenantId 当前用户所属租户（防止跨租户同名账号串查；可为 null）
	 */
	Map<String, Object> myLastLogin(String username, String userTenantId);

	/**
	 * 当前用户的最近操作记录（按 id 倒序最多 {@code limit} 条）。
	 * 每项包含 {@code title}、{@code requestMethod}、{@code status}、{@code duration}、{@code createTime}（{@code yyyy-MM-dd HH:mm:ss}）。
	 *
	 * @param operatorId 当前用户 ID 字符串（与 {@code sys_oper_log.operator} 落库口径一致）
	 * @param tenantId   当前视图租户编号；{@code null} 表示平台超管全平台口径
	 * @param limit      最大条数
	 */
	List<Map<String, Object>> myRecentOps(String operatorId, String tenantId, int limit);
}
