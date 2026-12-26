package com.mugsun.boot.gen;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.annotation.SaCheckPermission;
import com.mugsun.boot.common.repeat.RepeatSubmit;
import com.mugsun.boot.datasource.JdbcUrlMasker;
import com.mugsun.boot.gen.entity.GenColumn;
import com.mugsun.boot.gen.entity.GenTable;
import com.mugsun.boot.log.OperationLog;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.exception.ServiceException;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 在线代码生成：数据源信息 / 库表内省 / 元数据导入与字段级配置 / 增量同步 / 预览 / zip 下载。
 */
@RestController
@RequestMapping("/system/gen")
@SaCheckLogin
public class GenController {

	private final GenService genService;
	private final GenMetaService metaService;
	private final GenRenderService renderService;
	private final GenDatasourceService datasourceService;
	private final Environment env;

	public GenController(GenService genService, GenMetaService metaService, GenRenderService renderService,
						 GenDatasourceService datasourceService, Environment env) {
		this.genService = genService;
		this.metaService = metaService;
		this.renderService = renderService;
		this.datasourceService = datasourceService;
		this.env = env;
	}

	/** 当前数据源信息（只读，密码不下发，连接串脱敏） */
	@SaCheckPermission("sys:gen:list")
	@GetMapping("/datasource")
	public R<Map<String, Object>> datasource() {
		TenantContext.requirePlatformSuperAdmin();
		Map<String, Object> ds = new LinkedHashMap<>();
		ds.put("name", I18n.translate("主数据源"));
		// 数据源配置在 mybatis-flex.datasource.primary.*（本项目多数据源体系），非 spring.datasource.*
		ds.put("url", JdbcUrlMasker.mask(env.getProperty("mybatis-flex.datasource.primary.url")));
		ds.put("username", env.getProperty("mybatis-flex.datasource.primary.username"));
		ds.put("driver", env.getProperty("mybatis-flex.datasource.primary.driver-class-name"));
		return R.data(ds);
	}

	/** 数据库全部可导入业务表元数据（自动过滤受保护系统表）。不传数据源时读主库，传入时读已登记且连上的数据源。 */
	@SaCheckPermission("sys:gen:list")
	@GetMapping("/tables")
	public R<List<Map<String, Object>>> tables(@RequestParam(required = false) Long datasourceId) {
		TenantContext.requirePlatformSuperAdmin();
		List<Map<String, Object>> raw = datasourceId == null
			? genService.tables()
			: datasourceService.tables(datasourceId);
		List<Map<String, Object>> importable = raw.stream()
			.filter(t -> !DdlService.isProtectedTable(String.valueOf(t.get("name"))))
			.toList();
		return R.data(importable);
	}

	/** 导入库表为元数据配置（内省列 + 智能推断落 gen_table/gen_column），返回表配置 id */
	@SaCheckPermission("sys:gen:import")
	@RepeatSubmit
	@OperationLog("导入代码生成表")
	@PostMapping("/import")
	public R<Long> importTable(@RequestBody ImportParam param) {
		TenantContext.requirePlatformSuperAdmin();
		if (param == null || param.tableName() == null || param.tableName().isBlank()) {
			throw new ServiceException("请先选择要导入的表");
		}
		boolean existed = metaService.imported(param.tableName());
		Long id = metaService.importTable(param.tableName(), param.moduleName(),
			param.basePackage(), param.tablePrefix(), param.author());
		R<Long> body = R.data(id);
		body.setMsg(existed
			? "这张表已经导入过。配置已按当前库结构更新，改过的字段会保留"
			: "已导入。可以打开配置继续改字段，预览和下载会用这份配置");
		return body;
	}

	/** 删除导入的生成配置，不删数据库里的业务表 */
	@SaCheckPermission("sys:gen:edit")
	@RepeatSubmit
	@OperationLog("删除代码生成配置")
	@PostMapping("/remove")
	public R<Void> remove(@RequestParam Long tableId) {
		TenantContext.requirePlatformSuperAdmin();
		return R.success(metaService.remove(tableId));
	}

	/** 已导入的表配置列表 */
	@GetMapping("/list")
	@SaCheckPermission("sys:gen:list")
	public R<List<GenTable>> list() {
		TenantContext.requirePlatformSuperAdmin();
		return R.data(metaService.list());
	}

	/** 增量同步库表结构到元数据（保留已编辑的表级/字段级配置） */
	@SaCheckPermission("sys:gen:edit")
	@RepeatSubmit
	@OperationLog("同步代码生成表结构")
	@PostMapping("/sync")
	public R<Void> sync(@RequestParam Long tableId) {
		TenantContext.requirePlatformSuperAdmin();
		metaService.syncTable(tableId);
		return R.success("已按当前库表结构同步。你改过的字段配置会保留");
	}

	/** 读取某表元数据配置（表级 + 字段级） */
	@GetMapping("/meta")
	@SaCheckPermission("sys:gen:list")
	public R<Map<String, Object>> meta(@RequestParam Long tableId) {
		TenantContext.requirePlatformSuperAdmin();
		return R.data(metaService.config(tableId));
	}

	/** 保存表级 + 字段级在线配置 */
	@SaCheckPermission("sys:gen:edit")
	@RepeatSubmit
	@OperationLog("保存代码生成配置")
	@PostMapping("/meta/save")
	public R<Void> saveMeta(@RequestBody MetaSaveParam param) {
		TenantContext.requirePlatformSuperAdmin();
		if (param == null) {
			throw new ServiceException("表配置不存在");
		}
		metaService.saveConfig(param.table(), param.columns());
		return R.success("字段配置已保存。预览和下载会用这份配置");
	}

	/** 按元数据预览生成的全栈产物（对齐平台规约），返回 文件类别→内容 */
	@SaCheckPermission("sys:gen:preview")
	@GetMapping("/preview-meta")
	public R<Map<String, String>> previewMeta(@RequestParam Long tableId) {
		TenantContext.requirePlatformSuperAdmin();
		return R.data(renderService.preview(tableId));
	}

	/** 下载生成产物 zip（路径按工程结构组织，解压即入目录） */
	@SaCheckPermission("sys:gen:preview")
	@GetMapping("/download")
	public void download(@RequestParam Long tableId, jakarta.servlet.http.HttpServletResponse response) throws java.io.IOException {
		TenantContext.requirePlatformSuperAdmin();
		byte[] zip = renderService.zip(tableId);
		String filename = "mugsun-gen-" + tableId + ".zip";
		String encoded = java.net.URLEncoder.encode(filename, java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20");
		response.setContentType("application/zip");
		response.setHeader("Content-Disposition",
			"attachment; filename=\"" + filename + "\"; filename*=UTF-8''" + encoded);
		response.getOutputStream().write(zip);
		response.flushBuffer();
	}

	/** 导入参数：表名、模块名、基础包、表前缀、作者 */
	public record ImportParam(String tableName, String moduleName, String basePackage, String tablePrefix, String author) {
	}

	/** 元数据保存参数：表级配置 + 字段级配置列表 */
	public record MetaSaveParam(GenTable table, List<GenColumn> columns) {
	}
}
