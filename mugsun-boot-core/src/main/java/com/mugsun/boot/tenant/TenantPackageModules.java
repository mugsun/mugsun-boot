package com.mugsun.boot.tenant;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 租户套餐「功能模块」注册表：把请求路径映射到套餐可控模块（前端路由 name），供服务端按套餐动态强制访问。
 *
 * <p>设计取向（架构师决策）：mugsun 套餐 {@code menu_keys} 存的是前端路由 name、且租户管理员持通配 {@code *}，
 * 因此「套餐→role_menu 授权物化」的做法无法约束通配管理员；改采「请求期动态强制」——
 * 每请求按当前套餐即时判定，套餐变更即时生效、天然无授权漂移。
 *
 * <p>匹配规则（段感知，避免 {@code /system/dict} 误伤 {@code /system/dict-biz}）：
 * 路径命中前缀 P 当且仅当 {@code path.equals(P) || path.startsWith(P + "/")}。
 *
 * <p>豁免（不受套餐限制，防误伤）：① 跨模块只读助手后缀（选择器/字典运行时）；
 * ② 个人域与共享聚合读（工作台/顶栏/个人通知消息），此类为登录用户自有数据或平台公共内容，非「功能模块」。
 */
public final class TenantPackageModules {

	/** 受控功能模块：API 路径前缀 → 授权该前缀的前端路由 name 集合（任一在套餐内即放行） */
	private static final Map<String, Set<String>> GATED = new java.util.LinkedHashMap<>();

	static {
		GATED.put("/system/user", Set.of("User"));
		GATED.put("/system/role", Set.of("Role"));
		GATED.put("/system/menu", Set.of("Menus"));
		GATED.put("/system/dept", Set.of("Dept"));
		GATED.put("/system/post", Set.of("Post"));
		GATED.put("/system/param", Set.of("SysParam"));
		GATED.put("/system/dict-biz", Set.of("DictBiz"));
		GATED.put("/system/dict", Set.of("Dict"));
		GATED.put("/system/notice", Set.of("Notice"));
		GATED.put("/system/oss", Set.of("Oss"));
		GATED.put("/system/sms", Set.of("Sms"));
		GATED.put("/system/gen-scheme", Set.of("GenScheme"));
		GATED.put("/system/gen-datasource", Set.of("GenDatasource"));
		GATED.put("/system/gen", Set.of("Gen"));
		GATED.put("/system/form", Set.of("FormDesigner"));
		GATED.put("/system/online-form", Set.of("OnlineForm"));
		GATED.put("/system/flow", Set.of("FlowDef", "FlowTodo", "FlowCenter", "FlowRunning"));
		GATED.put("/system/job-server", Set.of("JobServer"));
		GATED.put("/system/job", Set.of("Job"));
		GATED.put("/system/report", Set.of("Report"));
		GATED.put("/system/region", Set.of("Region"));
		GATED.put("/system/login-log", Set.of("LoginLog"));
		GATED.put("/system/oper-log", Set.of("OperLog"));
		GATED.put("/system/data-audit", Set.of("DataAudit"));
		GATED.put("/system/help", Set.of("HelpDoc"));
		GATED.put("/system/changelog", Set.of("ChangeLog"));
		GATED.put("/system/feedback", Set.of("Feedback"));
		GATED.put("/system/message-template", Set.of("MessageTemplate"));
		GATED.put("/system/message", Set.of("MessageSend"));
		GATED.put("/system/mail-template", Set.of("MailTemplate"));
		GATED.put("/system/serial-number", Set.of("SerialNumber"));
		GATED.put("/system/client", Set.of("Client"));
		GATED.put("/system/oauth-client", Set.of("OauthClient"));
		GATED.put("/system/top-menu", Set.of("TopMenu"));
		GATED.put("/system/api-key-log", Set.of("ApiKey"));
		GATED.put("/system/api-log", Set.of("ApiLog"));
		GATED.put("/system/error-log", Set.of("ErrorLog"));
		GATED.put("/system/log", Set.of("ApiLog", "ErrorLog"));
		GATED.put("/system/usual-log", Set.of("UsualLog"));
		GATED.put("/system/file", Set.of("Attach"));
		GATED.put("/system/customer", Set.of("Customer"));
		GATED.put("/system/gis", Set.of("Gis", "GisWorkspace", "GisLab", "GisProvider", "GisLayer", "GisScene", "GisAnalyze"));
		GATED.put("/system/ai", Set.of(
			"Ai", "AiAssistant", "AiApp", "AiAppDesign", "AiKnowledge", "AiKnowledgeDetail",
			"AiDataset", "AiDatasetConfig", "AiDatasetRun", "AiDashboardDesign",
			"AiModel", "AiPrompt", "AiMcp", "AiVector", "AiDatasource", "AiChannel",
			"AiSecret", "AiConversation", "AiBilling", "AiQuota",
			"AiGenMindmap", "AiGenPoster", "AiGenArticle", "AiGenProduct",
			"AiGenMarketing", "AiGenSvg", "AiGenLayout"));
		GATED.put("/api/mcp", Set.of("Ai", "AiMcp"));
		GATED.put("/v1", Set.of("Ai", "AiSecret"));
		GATED.put("/system/track", Set.of(
			"Track", "TrackOverview", "TrackAsk", "TrackEvent", "TrackPerf",
			"TrackError", "TrackErrorIssue", "TrackReplay", "TrackUser",
			"TrackFunnel", "TrackSpatial", "TrackRetention", "TrackJourney", "TrackApp"));
	}

	/** 跨模块只读助手后缀（选择器 / 字典运行时批量），永远放行——套餐外模块仍可作只读选择器数据源 */
	private static final Set<String> HELPER_SUFFIXES = Set.of("select", "code-select", "batch", "tree", "lazy-tree");

	/** 个人域 / 共享聚合读前缀（工作台/顶栏/个人收件箱），登录用户自有数据或平台公共内容，不受套餐限制。
	 *  个人页（我的通知/我的消息）路由名不并入管理网关授权集，其个人端点一律在此豁免，杜绝「给个人页=解锁管理接口」。 */
	private static final List<String> SHARED_PREFIXES = List.of(
		"/system/workbench",
		"/system/changelog/recent",
		"/system/flow/my-todo",
		"/system/flow/history",
		"/system/notice/my",
		"/system/notice/read",
		"/system/feedback/submit",
		"/system/message/my",
		"/system/message/recent",
		"/system/message/unread-count",
		"/system/message/read",
		"/system/message/read-all",
		"/system/message/remove"
	);

	/**
	 * 平台超管专属路径（全方法）：平台级基础设施与全局配置的管理面，非平台超管访问一律拒绝。
	 * 判定依据：表无 tenant_id（平台全局）或资源属平台基础设施（会话/存储/缓存/调度/密钥），
	 * 租户管理员持通配 {@code *} 亦不得触达（生产安全红线，对抗审查实证类）。
	 */
	private static final List<String> PLATFORM_ONLY_PREFIXES = List.of(
		"/system/tenant",
		"/system/tenant-package",
		"/system/tenant-datasource",
		"/system/monitor",
		"/system/security",
		// 平台基础设施
		"/system/online",
		"/system/oss",
		"/system/cache",
		"/system/job-server",
		"/system/job",
		"/system/api-key",
		"/system/rate-limit",
		"/system/client",
		"/system/sms",
		// 代码生成与动态建表（读取主库坐标、读写无 tenant_id 元数据、共享库执行 DDL，仅平台超管）
		"/system/gen",
		"/system/gen-datasource",
		"/system/gen-scheme",
		// 平台全局配置（表无 tenant_id）
		"/system/notify",
		"/system/mail-template",
		"/system/serial-number",
		"/system/message-template",
		"/system/report",
		"/system/data-audit",
		"/system/oauth-log",
		// 演示端点（平台级演示，非租户功能）
		"/system/crypto",
		"/system/repeat",
		// 流程定义设计器（平台级定义；运行时 my-todo/history/task 等个人端点不受影响）
		"/system/flow/definitions",
		"/system/flow/deploy",
		"/system/flow/design",
		"/system/flow/design-graph",
		"/system/flow/definition",
		// 反馈管理面（个人提交 /system/feedback/submit 不受影响）
		"/system/feedback/page",
		"/system/feedback/detail",
		"/system/feedback/status",
		"/system/feedback/remove",
		// 反馈附件读取：不看租户取附件，只能给平台超管
		"/system/feedback/attachment"
	);

	/**
	 * 平台超管专属「写」路径：GET 只读放行（租户管理员授权 UI/字典运行时依赖菜单树等只读数据），
	 * 非 GET 写请求仅平台超管——sys_menu/sys_dict/sys_param 为平台全局表，租户不得改写。
	 * 业务字典按租户隔离，各租户在自己的权限内维护，不放进这份名单。
	 */
	private static final List<String> PLATFORM_WRITE_PREFIXES = List.of(
		"/system/menu",
		"/system/dict",
		"/system/param",
		"/system/holiday",
		"/system/client"
	);

	/**
	 * 平台租户专属「写」路径：表没有 tenant_id、全平台共用一份的内容（行政区划、帮助文档、更新日志）。
	 * 各租户照常读；非 GET 的写请求只收平台租户会话发来的，其他租户的管理员持通配 {@code *} 也不行。
	 * 和 {@link #PLATFORM_WRITE_PREFIXES} 的区别：那一份是系统配置，只给平台超管；
	 * 这一份是内容，平台租户内仍按权限码判断，可以授权专人维护，不要求内置管理员角色。
	 */
	private static final List<String> PLATFORM_TENANT_WRITE_PREFIXES = List.of(
		"/system/region",
		"/system/help",
		"/system/changelog"
	);

	/** 上面名单里的例外：读者动作（帮助文档浏览计数），所有租户都要能调 */
	private static final List<String> PLATFORM_TENANT_WRITE_EXEMPT = List.of(
		"/system/help/view"
	);

	private TenantPackageModules() {
	}

	/** 是否平台租户专属「写」路径（GET 只读放行，写操作只收平台租户的会话） */
	public static boolean isPlatformTenantWrite(String path) {
		if (matchesAny(path, PLATFORM_TENANT_WRITE_EXEMPT)) {
			return false;
		}
		return matchesAny(path, PLATFORM_TENANT_WRITE_PREFIXES);
	}

	/** 是否平台超管专属路径 */
	public static boolean isPlatformOnly(String path) {
		return matchesAny(path, PLATFORM_ONLY_PREFIXES);
	}

	/** 是否平台超管专属「写」路径（GET 只读放行，写操作仅平台超管；字典批量查询属全局共享只读助手，不算配置写） */
	public static boolean isPlatformWrite(String path) {
		if (path.startsWith("/system/dict/batch") || path.startsWith("/system/dict-biz/batch")) {
			return false;
		}
		return matchesAny(path, PLATFORM_WRITE_PREFIXES);
	}

	/**
	 * 是否命中显式归类的系统模块。助手后缀只影响套餐授权，不能单独使未知模块通过审计。
	 */
	public static boolean isClassified(String path) {
		return isPlatformOnly(path) || isPlatformWrite(path) || isPlatformTenantWrite(path)
			|| GATED.keySet().stream().anyMatch(prefix -> matchesPrefix(path, prefix));
	}

	/**
	 * 该路径受套餐管控所需的授权路由 name 集合：
	 * {@code null} 表示不受管控（豁免的助手/个人/共享路径，或未注册的公共模块）→ 放行。
	 */
	public static Set<String> gatedRouteNames(String path) {
		if (isExempt(path)) {
			return null;
		}
		for (Map.Entry<String, Set<String>> e : GATED.entrySet()) {
			if (matchesPrefix(path, e.getKey())) {
				return e.getValue();
			}
		}
		return null;
	}

	/**
	 * 菜单按前端页面精确授权。模块目录可以由任一子页面带出，但同模块的兄弟页面不能互相授权。
	 * 路由名只从 GATED 取，兼容旧版 /system/track-* 和多段的 /ai/app/design 等路径。
	 */
	public static Set<String> gatedMenuRouteNames(String path) {
		if (path == null || path.isBlank() || "/system/message".equals(path)) {
			return null;
		}
		String route = switch (path) {
			case "/system/log" -> "/system/oper-log";
			case "/system/attach" -> "/system/file";
			case "/system/form-designer" -> "/system/form";
			case "/system/help-doc" -> "/system/help";
			case "/system/message-send" -> "/system/message";
			case "/system/flow-graph" -> "/system/flow-def";
			case "/system/gen-modeling" -> "/system/gen";
			case "/open-platform/api-key", "/system/api-key" -> "/system/api-key-log";
			case "/open-platform/oauth-client" -> "/system/oauth-client";
			case "/saas/customer" -> "/system/customer";
			default -> path;
		};
		String page = route.startsWith("/system/") ? route.substring("/system".length()) : route;
		for (String root : List.of("/flow", "/track", "/ai", "/gis")) {
			if (!matchesPrefix(page, root) && !page.startsWith(root + "-")) {
				continue;
			}
			Set<String> names = GATED.get("/system" + root);
			if (page.equals(root) || page.endsWith("-group")) {
				return names;
			}
			String key = page.replace("/", "").replace("-", "");
			for (String name : names) {
				if (name.equalsIgnoreCase(key)) {
					return Set.of(name);
				}
			}
			// 未登记的模块内页面不能借任一兄弟页面过关。
			return Set.of();
		}
		return gatedRouteNames(route);
	}

	private static boolean isExempt(String path) {
		String seg = path.substring(path.lastIndexOf('/') + 1);
		if (HELPER_SUFFIXES.contains(seg)) {
			return true;
		}
		return matchesAny(path, SHARED_PREFIXES);
	}

	private static boolean matchesAny(String path, List<String> prefixes) {
		for (String p : prefixes) {
			if (matchesPrefix(path, p)) {
				return true;
			}
		}
		return false;
	}

	/** 段感知前缀匹配：path == P 或 path 以 P + "/" 开头 */
	private static boolean matchesPrefix(String path, String prefix) {
		return path.equals(prefix) || path.startsWith(prefix + "/");
	}
}
