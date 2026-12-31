package com.mugsun.boot.datascope;

import com.mugsun.boot.common.constant.DataScopeConstants;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.ToIntFunction;

/**
 * 已启用的数据权限规则快照。查询期只读这份内存，不在拼 SQL 时查库。
 */
public final class DataScopeRuleIndex {

	public record Hit(String table, String deptColumn, String userColumn, int scopeType) {
	}

	private static volatile Map<String, Hit> hits = Map.of();
	/** 是否已成功加载过至少一轮启用规则（语义同 ApiScopeIndex.loaded）：未加载时引擎拒绝放行 */
	private static volatile boolean loaded = false;
	private static final Object LOCK = new Object();
	private static final Set<String> managed = java.util.concurrent.ConcurrentHashMap.newKeySet();

	private DataScopeRuleIndex() {
	}

	public static Hit find(String tableName) {
		if (tableName == null) {
			return null;
		}
		return hits.get(tableName.toLowerCase());
	}

	public static List<Hit> snapshot() {
		return List.copyOf(hits.values());
	}

	/** 纯索引构建，保留最严规则的原记录，避免透视重建或修改运行时索引。 */
	public static <T> Map<String, T> strictest(List<T> enabled, Function<T, String> tableName,
											 ToIntFunction<T> scopeType) {
		Map<String, T> result = new LinkedHashMap<>();
		if (enabled != null) {
			for (T rule : enabled) {
				if (rule != null && tableName.apply(rule) != null) {
					result.merge(tableName.apply(rule).toLowerCase(), rule, (prev, next) ->
						rank(scopeType.applyAsInt(next)) > rank(scopeType.applyAsInt(prev)) ? next : prev);
				}
			}
		}
		return result;
	}

	/** 用当前启用规则重建受控表。同一张表保留更严的范围。 */
	public static void replace(List<Hit> enabled) {
		synchronized (LOCK) {
			Map<String, Hit> next = strictest(enabled, Hit::table, Hit::scopeType);
			next.replaceAll((table, hit) -> new Hit(table, hit.deptColumn(), hit.userColumn(), hit.scopeType()));
			for (String old : Set.copyOf(managed)) {
				if (!next.containsKey(old) && !"sys_user".equals(old)) {
					DataScopeTables.unregister(old);
				}
			}
			managed.clear();
			for (Hit hit : next.values()) {
				DataScopeTables.register(hit.table(), hit.deptColumn(), hit.userColumn());
				managed.add(hit.table());
			}
			if (!next.containsKey("sys_user")) {
				DataScopeTables.register("sys_user", "dept_id", "id");
			}
			hits = Map.copyOf(next);
			loaded = true;
		}
	}

	/** 规则是否至少成功加载过一轮；false 时引擎按拒绝处理（见 DataScopeEngine.apply） */
	public static boolean isLoaded() {
		return loaded;
	}

	public static int rank(int scope) {
		return switch (scope) {
			case DataScopeConstants.DEPT -> 2;
			case DataScopeConstants.DEPT_AND_CHILD, DataScopeConstants.CUSTOM_DEPT -> 3;
			case DataScopeConstants.SELF, DataScopeConstants.CUSTOM_SQL -> 4;
			default -> 0;
		};
	}

	/** 供测试观察当前快照是否为空。 */
	public static List<String> tables() {
		return new ArrayList<>(hits.keySet());
	}
}
