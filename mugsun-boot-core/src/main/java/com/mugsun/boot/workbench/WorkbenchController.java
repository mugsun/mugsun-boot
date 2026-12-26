package com.mugsun.boot.workbench;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.stp.StpUtil;
import cn.hutool.core.util.IdUtil;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.mugsun.boot.app.AppTodoReader;
import com.mugsun.boot.common.repeat.RepeatSubmit;
import com.mugsun.boot.gen.DbDialects;
import com.mugsun.boot.gen.RuntimeSql;
import com.mugsun.boot.system.service.NoticeReadService;
import com.mugsun.boot.system.service.NoticeViewer;
import com.mugsun.boot.system.spi.OverviewCounts;
import com.mugsun.boot.system.spi.SystemAnalyticsPort;
import com.mugsun.boot.workbench.entity.SysWorkbenchShortcut;
import com.mugsun.boot.workbench.mapper.SysWorkbenchShortcutMapper;
import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.query.QueryWrapper;
import com.mybatisflex.core.row.Db;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 首页工作台：概览统计 + 图表数据聚合（经 {@link SystemAnalyticsPort}）+ 待办（经 {@link AppTodoReader}）+
 * 未读通知（经 {@link NoticeReadService}）+ 每用户快捷入口持久化，零跨库 SQL，支持独立物理分库。
 */
@RestController
@RequestMapping("/system/workbench")
@SaCheckLogin
public class WorkbenchController {

	/** 通知管理权限码：持有者（超管通配）不受可见范围限制，与 SysNoticeController 同口径 */
	private static final String NOTICE_MANAGE = "sys:notice:manage";
	private static final Logger log = LoggerFactory.getLogger(WorkbenchController.class);

	private final SysWorkbenchShortcutMapper shortcutMapper;
	private final ObjectMapper objectMapper;
	private final SystemAnalyticsPort analyticsPort;
	private final AppTodoReader appTodoReader;
	private final NoticeReadService noticeReadService;

	public WorkbenchController(SysWorkbenchShortcutMapper shortcutMapper, ObjectMapper objectMapper,
							   SystemAnalyticsPort analyticsPort, AppTodoReader appTodoReader,
							   NoticeReadService noticeReadService) {
		this.shortcutMapper = shortcutMapper;
		this.objectMapper = objectMapper;
		this.analyticsPort = analyticsPort;
		this.appTodoReader = appTodoReader;
		this.noticeReadService = noticeReadService;
	}

	/** 概览：统计卡计数 + 图表聚合数据（按当前租户隔离；超管「查看全部」视图才给全平台口径） */
	@GetMapping("/overview")
	public R<Map<String, Object>> overview() {
		boolean isSuperAdmin = com.mugsun.boot.tenant.TenantContext.isPlatformSuperAdmin();
		String tenant = com.mugsun.boot.tenant.TenantContext.current();
		if (tenant == null && !isSuperAdmin) {
			throw new ServiceException("当前会话缺少租户上下文，请重新登录");
		}
		OverviewCounts counts = analyticsPort.overviewCounts(tenant);
		Map<String, Object> data = new LinkedHashMap<>();
		data.put("userCount", counts.userCount());
		data.put("deptCount", counts.deptCount());
		data.put("roleCount", counts.roleCount());
		data.put("todoCount", todoCount());
		data.put("noticeUnread", noticeUnread());

		Map<String, Object> charts = new LinkedHashMap<>();
		charts.put("userStatus", analyticsPort.queryDataset("user_status", tenant, Map.of()));
		// 逐租户分布属平台级敏感运营数据：仅平台超管可见；普通租户管理员不下发该键
		if (isSuperAdmin) {
			charts.put("tenantUser", analyticsPort.queryDataset("tenant_user", null, Map.of("labelTenant", "true")));
		}
		data.put("charts", charts);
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
			return appTodoReader.listOf(StpUtil.getLoginIdAsLong()).size();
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
}
