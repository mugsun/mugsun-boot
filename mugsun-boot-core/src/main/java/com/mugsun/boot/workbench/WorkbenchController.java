package com.mugsun.boot.workbench;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.stp.StpUtil;
import cn.hutool.core.util.IdUtil;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.mugsun.boot.app.AppTodoReader;
import com.mugsun.boot.common.repeat.RepeatSubmit;
import com.mugsun.core.datasource.ReadOnly;
import com.mugsun.boot.gen.DbDialects;
import com.mugsun.boot.gen.RuntimeSql;
import com.mugsun.boot.log.spi.WorkbenchLogPort;
import com.mugsun.boot.system.service.NoticeReadService;
import com.mugsun.boot.system.service.NoticeViewer;
import com.mugsun.boot.system.spi.OrgDirectoryPort;
import com.mugsun.boot.system.spi.OverviewCounts;
import com.mugsun.boot.system.spi.SystemAnalyticsPort;
import com.mugsun.boot.system.spi.UserProfile;
import com.mugsun.boot.tenant.TenantValidator;
import com.mugsun.boot.tenant.spi.TenantSnapshot;
import com.mugsun.boot.workbench.entity.SysWorkbenchShortcut;
import com.mugsun.boot.workbench.mapper.SysWorkbenchShortcutMapper;
import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.query.QueryWrapper;
import com.mybatisflex.core.row.Db;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.WebDataBinder;
import org.springframework.web.bind.annotation.*;

import java.beans.PropertyEditorSupport;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 首页工作台：概览统计 + 图表数据聚合（经 {@link SystemAnalyticsPort}）+ 活跃趋势与个人动态（经 {@link WorkbenchLogPort}）+
 * 待办（经 {@link AppTodoReader}）+ 未读通知（经 {@link NoticeReadService}）+ 每用户快捷入口持久化，零跨库 SQL，支持独立物理分库。
 */
@RestController
@RequestMapping("/system/workbench")
@SaCheckLogin
public class WorkbenchController {

	/** 通知管理权限码：持有者（超管通配）不受可见范围限制，与 SysNoticeController 同口径 */
	private static final String NOTICE_MANAGE = "sys:notice:manage";
	private static final int DEPT_USER_TOP_LIMIT = 8;
	private static final int RECENT_OPS_LIMIT = 6;
	private static final Logger log = LoggerFactory.getLogger(WorkbenchController.class);

	private final SysWorkbenchShortcutMapper shortcutMapper;
	private final ObjectMapper objectMapper;
	private final SystemAnalyticsPort analyticsPort;
	private final AppTodoReader appTodoReader;
	private final NoticeReadService noticeReadService;
	private final WorkbenchLogPort workbenchLogPort;
	private final OrgDirectoryPort orgDirectoryPort;
	private final TenantValidator tenantValidator;

	public WorkbenchController(SysWorkbenchShortcutMapper shortcutMapper, ObjectMapper objectMapper,
							   SystemAnalyticsPort analyticsPort, AppTodoReader appTodoReader,
							   NoticeReadService noticeReadService, WorkbenchLogPort workbenchLogPort,
							   OrgDirectoryPort orgDirectoryPort, TenantValidator tenantValidator) {
		this.shortcutMapper = shortcutMapper;
		this.objectMapper = objectMapper;
		this.analyticsPort = analyticsPort;
		this.appTodoReader = appTodoReader;
		this.noticeReadService = noticeReadService;
		this.workbenchLogPort = workbenchLogPort;
		this.orgDirectoryPort = orgDirectoryPort;
		this.tenantValidator = tenantValidator;
	}

	/** 保留既有无参 Java 调用。 */
	@ReadOnly
	public R<Map<String, Object>> overview() {
		return overview(7);
	}

	/** 非数字和溢出值也按默认窗口处理，避免在 MVC 参数转换阶段返回 400。 */
	@InitBinder("days")
	void bindDays(WebDataBinder binder) {
		binder.registerCustomEditor(int.class, new PropertyEditorSupport() {
			@Override
			public void setAsText(String text) {
				try {
					setValue(Integer.parseInt(text.trim()));
				} catch (NumberFormatException ignored) {
					setValue(7);
				}
			}
		});
	}

	/** 概览按当前租户隔离，超管「查看全部」视图才给全平台口径。 */
	@GetMapping("/overview")
	@ReadOnly
	public R<Map<String, Object>> overview(@RequestParam(defaultValue = "7") int days) {
		days = WorkbenchLogPort.normalizeDays(days);
		boolean isSuperAdmin = com.mugsun.boot.tenant.TenantContext.isPlatformSuperAdmin();
		String tenant = com.mugsun.boot.tenant.TenantContext.current();
		if (tenant == null && !isSuperAdmin) {
			throw new ServiceException("当前会话缺少租户上下文，请重新登录");
		}
		OverviewCounts counts = analyticsPort.overviewCounts(tenant);
		List<Map<String, Object>> activity = safeActivity(tenant, days);
		Map<String, Object> todayBucket = activity.getLast();

		UserProfile currentProfile = safeCurrentProfile();
		String effectiveTenantId = tenant != null ? tenant
			: (currentProfile == null ? null : currentProfile.tenantId());
		boolean tenantViewAll = tenant == null && isSuperAdmin;

		Map<String, Object> data = new LinkedHashMap<>();
		data.put("userCount", counts.userCount());
		data.put("deptCount", counts.deptCount());
		data.put("roleCount", counts.roleCount());
		long pending = todoCount();
		long unread = noticeUnread();
		data.put("todoCount", pending);
		data.put("pendingTodoCount", pending);
		data.put("noticeUnread", unread);
		data.put("unreadNoticeCount", unread);
		data.put("activityDays", days);
		data.put("todayLoginCount", toLong(todayBucket.get("loginCount")));
		data.put("todayOperCount", toLong(todayBucket.get("operCount")));
		data.put("currentTenantId", effectiveTenantId);
		data.put("currentTenantName", safeTenantName(effectiveTenantId));
		data.put("tenantViewAll", tenantViewAll);

		Map<String, Object> charts = new LinkedHashMap<>();
		charts.put("userStatus", analyticsPort.queryDataset("user_status", tenant, Map.of()));
		// 逐租户分布属平台级敏感运营数据：仅平台超管可见；普通租户管理员不下发该键
		if (isSuperAdmin) {
			charts.put("tenantUser", analyticsPort.queryDataset("tenant_user", null, Map.of("labelTenant", "true")));
		}
		charts.put("deptUser", safeDeptUser(tenant));
		charts.put("activity7d", activity);
		data.put("charts", charts);
		data.put("myLastLogin", safeMyLastLogin(currentProfile));
		data.put("myRecentOps", safeMyRecentOps(tenant));
		return R.data(data);
	}

	/** 当前用户快捷入口 JSON（无则 null，前端用内置默认） */
	@GetMapping("/shortcuts")
	public R<String> shortcuts() {
		SysWorkbenchShortcut cfg = shortcutMapper.selectOneByQuery(
			QueryWrapper.create().eq("user_id", StpUtil.getLoginIdAsLong()));
		return R.data(cfg == null ? null : cfg.getConfigJson());
	}

	/** 保存快捷入口（原子 upsert，按当前登录用户归并） */
	@RepeatSubmit
	@PostMapping("/shortcuts")
	public R<Void> saveShortcuts(@RequestBody Map<String, String> body) {
		if (body == null || body.get("configJson") == null || body.get("configJson").isBlank()) {
			throw new ServiceException("请先选择要放在首页的入口。可以多选，也可以全部取消后再保存");
		}
		String json = body.get("configJson").trim();
		if (json.length() > 20000) {
			throw new ServiceException("选择的入口太多。请少留几个再保存");
		}
		JsonNode node;
		try {
			node = objectMapper.readTree(json);
		} catch (Exception e) {
			throw new ServiceException("快捷入口不是合法内容。请回到首页重新选择后再保存");
		}
		if (!node.isArray()) {
			throw new ServiceException("快捷入口需要是一组页面。请回到首页重新选择后再保存");
		}
		if (node.size() > 16) {
			throw new ServiceException("首页最多放 16 个入口。请少选几个再保存");
		}
		List<Map<String, String>> sanitized = new ArrayList<>();
		for (JsonNode item : node) {
			if (!item.isObject()) {
				throw new ServiceException("有入口格式无效。请回到首页重新选择后再保存");
			}
			String name = item.path("name").asText("").trim();
			String path = item.path("path").asText("").trim();
			if (name.isEmpty() || name.length() > 64) {
				throw new ServiceException("入口名称请控制在 64 个字以内。请回到首页重新选择");
			}
			if (!path.startsWith("/") || path.length() > 128 || path.contains("..")
				|| path.contains("://") || path.contains("<") || path.contains(" ")) {
				throw new ServiceException("有入口不是本系统的页面。请回到首页重新选择");
			}
			Map<String, String> entry = new LinkedHashMap<>();
			entry.put("name", name);
			entry.put("path", path);
			sanitized.add(entry);
		}
		try {
			String cleanJson = objectMapper.writeValueAsString(sanitized);
			Db.updateBySql(RuntimeSql.upsertWorkbenchShortcut(DbDialects.current()),
				IdUtil.getSnowflakeNextId(), StpUtil.getLoginIdAsLong(), cleanJson);
		} catch (Exception e) {
			log.warn("保存工作台入口失败: {}", e.getClass().getSimpleName());
			throw new ServiceException("这次没有保存成功。请重新选择入口后再试");
		}
		if (node.isEmpty()) {
			return R.success("已清空。首页会显示还没配置，点编辑可以再选");
		}
		return R.success(I18n.get("已保存 {0} 个入口。回到首页就能点开", node.size()));
	}

	/** 我的待办数：委托 AppTodoReader（微服务版跨服务调审批流服务；未部署时优雅降级为 0） */
	private long todoCount() {
		try {
			return appTodoReader.countOf(StpUtil.getLoginIdAsLong());
		} catch (RuntimeException e) {
			log.warn("工作台查询待办数失败（已降级为 0）：{}", e.getMessage());
			return 0L;
		}
	}

	/** 我的未读通知数：复用 NoticeReadService，与 SysNoticeController 同口径且零跨库 SQL */
	private long noticeUnread() {
		NoticeViewer viewer = new NoticeViewer(StpUtil.getLoginIdAsLong(), StpUtil.hasPermission(NOTICE_MANAGE));
		return noticeReadService.unreadCount(viewer);
	}

	/** 日趋势不可用时按原窗口补零，确保今日统计不会取到其他日期。 */
	private List<Map<String, Object>> safeActivity(String tenant, int days) {
		try {
			List<Map<String, Object>> rows = days == 7
				? workbenchLogPort.activity7d(tenant) : workbenchLogPort.activity(tenant, days);
			if (rows != null && rows.size() == days) {
				return rows;
			}
		} catch (RuntimeException e) {
			log.warn("工作台查询近 {} 日活跃趋势失败（已降级为全零）：{}", days, e.getMessage());
		}
		return zeroActivity(LocalDate.now(), days);
	}

	/** 部门人员分布 Top 8（复用 SystemAnalyticsPort.dept_user，异常优雅降级为空列表） */
	private List<Map<String, Object>> safeDeptUser(String tenant) {
		try {
			List<Map<String, Object>> rows = analyticsPort.queryDataset(
				"dept_user", tenant, Map.of("limit", String.valueOf(DEPT_USER_TOP_LIMIT)));
			if (rows == null || rows.isEmpty()) {
				return List.of();
			}
			return rows.size() > DEPT_USER_TOP_LIMIT ? new ArrayList<>(rows.subList(0, DEPT_USER_TOP_LIMIT)) : rows;
		} catch (RuntimeException e) {
			log.warn("工作台查询部门人员分布失败（已降级为空）：{}", e.getMessage());
			return List.of();
		}
	}

	private UserProfile safeCurrentProfile() {
		try {
			return orgDirectoryPort.findUserById(StpUtil.getLoginIdAsLong());
		} catch (RuntimeException e) {
			log.warn("工作台查询当前用户信息失败（已降级为 null）：{}", e.getMessage());
			return null;
		}
	}

	private String safeTenantName(String tenantId) {
		if (tenantId == null || tenantId.isBlank()) {
			return null;
		}
		try {
			TenantSnapshot snapshot = tenantValidator.loadTenant(tenantId);
			if (snapshot != null && snapshot.tenantName() != null && !snapshot.tenantName().isBlank()) {
				return snapshot.tenantName().trim();
			}
			return null;
		} catch (RuntimeException e) {
			log.warn("工作台查询租户名称失败（已降级为 null）：{}", e.getMessage());
			return null;
		}
	}

	/** 当前用户上次成功登录记录（经 OrgDirectoryPort 解析账号与归属租户，异常优雅降级为 null） */
	private Map<String, Object> safeMyLastLogin(UserProfile profile) {
		try {
			if (profile == null || profile.username() == null || profile.username().isBlank()) {
				return null;
			}
			return workbenchLogPort.myLastLogin(profile.username(), profile.tenantId());
		} catch (RuntimeException e) {
			log.warn("工作台查询上次登录记录失败（已降级为 null）：{}", e.getMessage());
			return null;
		}
	}

	/** 当前用户最近 6 条操作记录（按 sys_oper_log.operator = 当前用户 ID 过滤，异常优雅降级为空列表） */
	private List<Map<String, Object>> safeMyRecentOps(String tenant) {
		try {
			String operatorId = String.valueOf(StpUtil.getLoginIdAsLong());
			List<Map<String, Object>> rows = workbenchLogPort.myRecentOps(operatorId, tenant, RECENT_OPS_LIMIT);
			return rows == null ? List.of() : rows;
		} catch (RuntimeException e) {
			log.warn("工作台查询个人最近操作失败（已降级为空）：{}", e.getMessage());
			return List.of();
		}
	}

	private static List<Map<String, Object>> zeroActivity(LocalDate today, int days) {
		LocalDate start = today.minusDays(days - 1L);
		List<Map<String, Object>> list = new ArrayList<>(days);
		for (int i = 0; i < days; i++) {
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("date", start.plusDays(i).toString());
			item.put("loginCount", 0L);
			item.put("operCount", 0L);
			list.add(item);
		}
		return list;
	}

	private static long toLong(Object val) {
		if (val instanceof Number n) {
			return n.longValue();
		}
		return 0L;
	}
}
