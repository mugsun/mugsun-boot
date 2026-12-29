package com.mugsun.boot.system.controller;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.annotation.SaCheckPermission;
import cn.dev33.satoken.annotation.SaMode;
import com.mugsun.boot.common.repeat.RepeatSubmit;
import com.mugsun.boot.common.web.PageBounds;
import com.mugsun.boot.datasource.ReadOnly;
import com.mugsun.boot.system.entity.SysReport;
import com.mugsun.boot.system.mapper.SysReportMapper;
import com.mugsun.boot.system.spi.ReportDatasetMeta;
import com.mugsun.boot.system.spi.SystemAnalyticsPort;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 现代无状态报表服务：JSON 模板定义 + 白名单参数化数据集 SPI（{@link SystemAnalyticsPort}）+
 * 多图汇总预览 + 无状态流式 CSV/JSON 导出；零 {@code HttpSession}、零跨库 SQL，天然支持多副本水平扩展与物理分库。
 */
@RestController
@RequestMapping("/system/report")
@SaCheckLogin
public class SysReportController {

	private static final Pattern DATASET_IN_CHARTS = Pattern.compile("\"dataset\"\\s*:\\s*\"([a-z0-9_]{1,64})\"");

	private final SysReportMapper reportMapper;
	private final SystemAnalyticsPort analyticsPort;

	public SysReportController(SysReportMapper reportMapper, SystemAnalyticsPort analyticsPort) {
		this.reportMapper = reportMapper;
		this.analyticsPort = analyticsPort;
	}

	/** 可选内置数据集列表（含分类、说明与列定义，向后兼容 key/label 字段） */
	@GetMapping("/datasets")
	@SaCheckPermission(value = {"sys:report:list", "sys:report:save"}, mode = SaMode.OR)
	public R<List<Map<String, Object>>> datasets() {
		return R.data(analyticsPort.listDatasets().stream()
			.map(d -> {
				Map<String, Object> item = new LinkedHashMap<>();
				item.put("key", d.key());
				item.put("label", I18n.translate(d.label()));
				item.put("category", d.category());
				item.put("description", I18n.translate(d.description()));
				item.put("columns", d.columns());
				return item;
			})
			.toList());
	}

	@GetMapping("/list")
	@ReadOnly
	@SaCheckPermission(value = {"sys:report:list", "sys:report:save"}, mode = SaMode.OR)
	public R<List<SysReport>> list(@RequestParam(required = false) String name) {
		QueryWrapper query = QueryWrapper.create()
			.select("id", "report_name", "report_key", "chart_type", "remark", "create_time", "update_time")
			.orderBy("id", false).limit(500);
		if (name != null && !name.isBlank()) {
			query.like("report_name", PageBounds.escapeLike(name.trim()));
		}
		return R.data(reportMapper.selectListByQuery(query));
	}

	@GetMapping("/detail")
	@SaCheckPermission(value = {"sys:report:list", "sys:report:save"}, mode = SaMode.OR)
	public R<SysReport> detail(@RequestParam Long id) {
		return R.data(reportMapper.selectOneById(id));
	}

	/** 报表设计：保存报表定义 */
	@SaCheckPermission("sys:report:save")
	@RepeatSubmit(message = "请勿重复保存。请刷新列表确认这张报表是否已经记下")
	@PostMapping("/submit")
	public R<Void> submit(@RequestBody SysReport report) {
		prepare(report);
		if (report.getId() == null) {
			SysReport row = new SysReport();
			row.setReportName(report.getReportName());
			row.setReportKey(report.getReportKey());
			row.setCharts(report.getCharts());
			row.setRemark(report.getRemark());
			row.sanitizeForInsert();
			reportMapper.insertSelective(row);
		} else {
			SysReport existing = reportMapper.selectOneById(report.getId());
			if (existing == null) {
				throw new ServiceException("报表不存在，或已被删除，请刷新列表后重试");
			}
			existing.setReportName(report.getReportName());
			existing.setReportKey(report.getReportKey());
			existing.setCharts(report.getCharts());
			existing.setRemark(report.getRemark());
			existing.sanitizeForUpdate();
			reportMapper.update(existing);
		}
		return R.success("已保存。可以在列表里预览这张报表");
	}

	@SaCheckPermission("sys:report:remove")
	@RepeatSubmit(message = "请勿重复删除。请刷新列表确认是否已经删掉")
	@PostMapping("/remove/{id}")
	public R<Void> remove(@PathVariable Long id) {
		if (reportMapper.selectOneById(id) == null) {
			throw new ServiceException("报表不存在，或已被删除，请刷新列表后重试");
		}
		reportMapper.deleteById(id);
		return R.success("已删除。已从列表中移除");
	}

	/** 批量删除。没勾选、或勾选的都已不在时说明下一步。 */
	@SaCheckPermission("sys:report:remove")
	@RepeatSubmit(message = "请勿重复删除。请刷新列表确认是否已经删掉")
	@Transactional(rollbackFor = Exception.class)
	@PostMapping("/remove")
	public R<Void> removeBatch(@RequestBody Map<String, Object> body) {
		List<Long> ids = longsOf(body == null ? null : body.get("ids"));
		if (ids.isEmpty()) {
			throw new ServiceException("请先勾选要删除的报表");
		}
		PageBounds.requireBatchLimit(ids);
		List<Long> distinct = ids.stream().distinct().toList();
		List<SysReport> found = reportMapper.selectListByIds(distinct);
		if (found.isEmpty()) {
			throw new ServiceException("所选报表不存在或已被删除，请刷新列表后重试");
		}
		List<Long> foundIds = found.stream().map(SysReport::getId).toList();
		reportMapper.deleteBatchByIds(foundIds);
		return R.success(I18n.get("已删除 {0} 张报表", foundIds.size()));
	}

	/** 报表预览：按报表定义的主数据集执行无状态聚合（支持关键字与条数过滤） */
	@GetMapping("/preview")
	@ReadOnly
	@SaCheckPermission(value = {"sys:report:list", "sys:report:save"}, mode = SaMode.OR)
	public R<List<Map<String, Object>>> preview(@RequestParam Long id,
												@RequestParam(required = false) String keyword,
												@RequestParam(required = false) Integer limit) {
		SysReport report = requireReport(id);
		return R.data(executeDataset(report.getReportKey(), keyword, limit));
	}

	/** 数据集预览：按内置数据集 key 执行聚合（多图表仪表盘按图逐个取数） */
	@GetMapping("/preview-dataset")
	@ReadOnly
	@SaCheckPermission(value = {"sys:report:list", "sys:report:save"}, mode = SaMode.OR)
	public R<List<Map<String, Object>>> previewDataset(@RequestParam String key,
													   @RequestParam(required = false) String keyword,
													   @RequestParam(required = false) Integer limit) {
		return R.data(executeDataset(key, keyword, limit));
	}

	/** 无状态报表整包汇总：一次返回定义、全部图表数据集及合计/最大值统计，适合多副本水平扩展 */
	@SaCheckPermission(value = {"sys:report:list", "sys:report:save"}, mode = SaMode.OR)
	@GetMapping("/summary")
	public R<Map<String, Object>> summary(@RequestParam Long id,
										  @RequestParam(required = false) String keyword,
										  @RequestParam(required = false) Integer limit) {
		SysReport report = requireReport(id);
		List<String> keys = datasetsOf(report).stream().distinct().toList();
		Map<String, Object> series = new LinkedHashMap<>();
		for (String key : keys) {
			List<Map<String, Object>> rows = executeDataset(key, keyword, limit);
			long total = rows.stream()
				.mapToLong(r -> r.get("value") instanceof Number n ? n.longValue() : 0L)
				.sum();
			long max = rows.stream()
				.mapToLong(r -> r.get("value") instanceof Number n ? n.longValue() : 0L)
				.max().orElse(0L);
			Map<String, Object> block = new LinkedHashMap<>();
			block.put("rows", rows);
			block.put("count", rows.size());
			block.put("total", total);
			block.put("max", max);
			series.put(key, block);
		}
		Map<String, Object> bundle = new LinkedHashMap<>();
		bundle.put("report", report);
		bundle.put("datasets", series);
		return R.data(bundle);
	}

	/** 无状态报表导出：支持 CSV（带 UTF-8 BOM 适配 Excel 中文）与 JSON，按 id 或 key 导出，零会话状态 */
	@SaCheckPermission(value = {"sys:report:list", "sys:report:save"}, mode = SaMode.OR)
	@GetMapping("/export")
	public ResponseEntity<byte[]> export(@RequestParam(required = false) Long id,
										 @RequestParam(required = false) String key,
										 @RequestParam(defaultValue = "csv") String format,
										 @RequestParam(required = false) String keyword,
										 @RequestParam(required = false) Integer limit) {
		String datasetKey = key;
		String baseName = "report";
		if (id != null) {
			SysReport report = requireReport(id);
			datasetKey = report.getReportKey();
			baseName = report.getReportName().replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
		}
		List<Map<String, Object>> rows = executeDataset(datasetKey, keyword, limit);
		String fmt = format == null ? "csv" : format.trim().toLowerCase();
		if ("json".equals(fmt)) {
			StringBuilder json = new StringBuilder("[");
			for (int i = 0; i < rows.size(); i++) {
				if (i > 0) {
					json.append(',');
				}
				Map<String, Object> r = rows.get(i);
				json.append("{\"name\":").append(jsonStr(r.get("name")))
					.append(",\"key\":").append(jsonStr(r.get("key")))
					.append(",\"value\":").append(r.get("value") instanceof Number n ? n.longValue() : 0L)
					.append('}');
			}
			json.append(']');
			HttpHeaders headers = new HttpHeaders();
			headers.setContentType(MediaType.APPLICATION_JSON);
			headers.setContentDisposition(ContentDisposition.attachment()
				.filename(baseName + ".json", StandardCharsets.UTF_8).build());
			return ResponseEntity.ok().headers(headers).body(json.toString().getBytes(StandardCharsets.UTF_8));
		}
		if (!"csv".equals(fmt)) {
			throw new ServiceException("导出格式仅支持 csv 或 json");
		}
		StringBuilder csv = new StringBuilder("\uFEFFname,key,value\r\n");
		for (Map<String, Object> r : rows) {
			csv.append(csvCell(r.get("name"))).append(',')
				.append(csvCell(r.get("key"))).append(',')
				.append(r.get("value") instanceof Number n ? n.longValue() : 0L)
				.append("\r\n");
		}
		HttpHeaders headers = new HttpHeaders();
		headers.setContentType(new MediaType("text", "csv", StandardCharsets.UTF_8));
		headers.setContentDisposition(ContentDisposition.attachment()
			.filename(baseName + ".csv", StandardCharsets.UTF_8).build());
		return ResponseEntity.ok().headers(headers).body(csv.toString().getBytes(StandardCharsets.UTF_8));
	}

	private SysReport requireReport(Long id) {
		SysReport report = reportMapper.selectOneById(id);
		if (report == null) {
			throw new ServiceException("报表不存在，或已被删除，请刷新列表后重试");
		}
		return report;
	}

	private List<Map<String, Object>> executeDataset(String key, String keyword, Integer limit) {
		if (!analyticsPort.supportsDataset(key)) {
			throw new ServiceException("请从下拉里选择已有的数据集，再预览");
		}
		Map<String, String> filters = new LinkedHashMap<>();
		if (keyword != null && !keyword.isBlank()) {
			filters.put("keyword", keyword.trim());
		}
		if (limit != null && limit > 0) {
			filters.put("limit", String.valueOf(limit));
		}
		// 租户分布数据集默认平台口径；其余按当前租户过滤（与工作台同口径）
		// 纵深防御：请求级 TenantGuardInterceptor 已把 /system/report 收在平台超管路径内，
		// 这里再显式收口，保证控制器单独部署（如微服务报表服务）时也不会把全平台人数下发
		if ("tenant_user".equals(key) && !TenantContext.isPlatformSuperAdmin()) {
			throw new ServiceException("租户用户数仅平台超管可查看");
		}
		String tenant = "tenant_user".equals(key) ? null : TenantContext.current();
		return analyticsPort.queryDataset(key, tenant, filters);
	}

	/** 名称、数据集和图表配置在落库前收口，避免空名称或任意数据集标识写进去。 */
	private void prepare(SysReport report) {
		if (report == null || report.getReportName() == null || report.getReportName().isBlank()) {
			throw new ServiceException("请填写报表名称");
		}
		String name = report.getReportName().trim();
		if (name.length() > 128) {
			throw new ServiceException("报表名称请控制在 128 字以内");
		}
		report.setReportName(name);
		if (report.getCharts() != null && report.getCharts().length() > 16_384) {
			throw new ServiceException("图表配置内容过长，请精简后再保存");
		}
		List<String> datasets = datasetsOf(report);
		if (datasets.isEmpty()) {
			throw new ServiceException("请至少添加一张图，并从下拉里选择数据集");
		}
		if (datasets.size() > 12) {
			throw new ServiceException("单张报表最多配置 12 个图表");
		}
		for (String dataset : datasets) {
			if (!analyticsPort.supportsDataset(dataset)) {
				throw new ServiceException("请从下拉里选择已有的数据集，再保存");
			}
		}
		report.setReportKey(datasets.get(0));
		SysReport same = reportMapper.selectOneByQuery(QueryWrapper.create().eq("report_name", name));
		if (same != null && (report.getId() == null || !same.getId().equals(report.getId()))) {
			throw new ServiceException("报表名称已存在，请更换后重试");
		}
	}

	private List<String> datasetsOf(SysReport report) {
		List<String> datasets = new ArrayList<>();
		if (report.getCharts() != null && !report.getCharts().isBlank()) {
			Matcher matcher = DATASET_IN_CHARTS.matcher(report.getCharts());
			while (matcher.find()) {
				datasets.add(matcher.group(1));
			}
			if (datasets.isEmpty()) {
				throw new ServiceException("请为每张图从下拉里选择数据集");
			}
			return datasets;
		}
		if (report.getReportKey() != null && !report.getReportKey().isBlank()) {
			datasets.add(report.getReportKey().trim());
		}
		return datasets;
	}

	private List<Long> longsOf(Object raw) {
		List<Long> ids = new ArrayList<>();
		if (!(raw instanceof List<?> list)) {
			return ids;
		}
		for (Object item : list) {
			if (item == null || item.toString().isBlank()) {
				continue;
			}
			try {
				ids.add(Long.valueOf(item.toString()));
			} catch (NumberFormatException ex) {
				throw new ServiceException("报表编号请填写数字，可以从列表里复制");
			}
		}
		return ids;
	}

	private static String csvCell(Object value) {
		if (value == null) {
			return "";
		}
		String s = String.valueOf(value);
		// 防 CSV 公式注入（= / + / - / @ 开头加单引号）
		if (!s.isEmpty() && ("=+-@".indexOf(s.charAt(0)) >= 0)) {
			s = "'" + s;
		}
		if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
			return "\"" + s.replace("\"", "\"\"") + "\"";
		}
		return s;
	}

	private static String jsonStr(Object value) {
		if (value == null) {
			return "null";
		}
		String s = String.valueOf(value)
			.replace("\\", "\\\\")
			.replace("\"", "\\\"")
			.replace("\n", "\\n")
			.replace("\r", "\\r");
		return "\"" + s + "\"";
	}
}
