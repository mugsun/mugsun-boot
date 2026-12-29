package com.mugsun.boot.common.perm;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 已启用的接口权限快照。请求期只读内存，不在拦截时查库。
 */
public final class ApiScopeIndex {

	public record Rule(long id, String name, String path) {
	}

	private static volatile List<Rule> rules = List.of();
	/** 规则 id → 已授权的「租户编号 + 角色编码」 */
	private static volatile Map<Long, Set<String>> grants = Map.of();
	/**
	 * 是否已成功加载过至少一轮快照。false = 还没加载成功（启动期系统服务不可达等），
	 * 此时快照为空不代表「没有规则」，守卫必须拒绝而不是放行（架构第 6 项）。
	 * replace() 调用后为 true——空规则清单若是真加载来的（确实没启用任何规则），
	 * loaded 同样为 true，放行行为不变。
	 */
	private static volatile boolean loaded = false;

	private static final Object LOCK = new Object();

	private ApiScopeIndex() {
	}

	public static void replace(List<Rule> enabled, Map<Long, Set<String>> granted) {
		synchronized (LOCK) {
			rules = enabled == null ? List.of() : List.copyOf(enabled);
			grants = granted == null ? Map.of() : Map.copyOf(granted);
			loaded = true;
		}
	}

	/** 快照是否至少成功加载过一轮；false 时按未就绪处理（拒绝），不能当作「无规则=全放行」 */
	public static boolean isLoaded() {
		return loaded;
	}

	public static String grantKey(String tenantId, String roleCode) {
		return (tenantId == null ? "" : tenantId) + "\u001f" + (roleCode == null ? "" : roleCode);
	}

	public static List<Rule> snapshot() {
		return rules;
	}

	/** 命中最长路径。路径本身或更长的子路径都算命中。 */
	public static Rule match(String uri) {
		if (uri == null || uri.isBlank()) {
			return null;
		}
		String path = uri;
		int query = path.indexOf('?');
		if (query >= 0) {
			path = path.substring(0, query);
		}
		if (path.length() > 1 && path.endsWith("/")) {
			path = path.substring(0, path.length() - 1);
		}
		Rule best = null;
		for (Rule rule : rules) {
			if (!covers(rule.path(), path)) {
				continue;
			}
			if (best == null || rule.path().length() > best.path().length()) {
				best = rule;
			}
		}
		return best;
	}

	public static boolean allowed(long ruleId, String tenantId, Collection<String> roleCodes) {
		if (roleCodes == null || roleCodes.isEmpty()) {
			return false;
		}
		Set<String> granted = grants.get(ruleId);
		if (granted == null || granted.isEmpty()) {
			return false;
		}
		for (String code : roleCodes) {
			if (code != null && granted.contains(grantKey(tenantId, code))) {
				return true;
			}
		}
		return false;
	}

	public static int grantCount(long ruleId) {
		Set<String> granted = grants.get(ruleId);
		return granted == null ? 0 : granted.size();
	}

	private static boolean covers(String rulePath, String requestPath) {
		return requestPath.equals(rulePath) || requestPath.startsWith(rulePath + "/");
	}
}
