package com.mugsun.boot.gis.controller;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.annotation.SaCheckPermission;
import cn.dev33.satoken.annotation.SaMode;
import cn.hutool.crypto.digest.DigestUtil;
import tools.jackson.databind.ObjectMapper;
import com.mugsun.boot.common.i18n.Sentences;
import com.mugsun.boot.common.repeat.RepeatSubmit;
import com.mugsun.core.datasource.ReadOnly;
import com.mugsun.boot.gis.GisAnalyzeService;
import com.mugsun.boot.gis.Gis3dTilesSpec;
import com.mugsun.boot.gis.GisConstants;
import com.mugsun.boot.gis.GisFeatureStore;
import com.mugsun.boot.gis.GisFormatService;
import com.mugsun.boot.gis.GisModuleService;
import com.mugsun.boot.gis.GisRasterSpec;
import com.mugsun.boot.gis.entity.GisLayer;
import com.mugsun.boot.gis.mapper.GisLayerMapper;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import com.mugsun.boot.common.web.PageBounds;

/**
 * 通用图层库：入站任意可识别坐标 → WGS84 FeatureCollection 落库，工作台按 layerId 叠加。
 */
@RestController
@RequestMapping("/system/gis/layer")
@SaCheckLogin
public class GisLayerController {

	private static final String[] LIST_COLUMNS = {
		"id", "tenant_id", "name", "kind", "crs", "feature_count", "bbox", "status", "remark",
		"create_time", "update_time"
	};

	private final GisModuleService moduleService;
	private final GisFormatService formatService;
	private final GisLayerMapper layerMapper;
	private final ObjectMapper objectMapper;
	private final GisFeatureStore featureStore;

	public GisLayerController(GisModuleService moduleService, GisFormatService formatService,
							  GisLayerMapper layerMapper, ObjectMapper objectMapper,
							  GisFeatureStore featureStore) {
		this.moduleService = moduleService;
		this.formatService = formatService;
		this.layerMapper = layerMapper;
		this.objectMapper = objectMapper;
		this.featureStore = featureStore;
	}

	@GetMapping("/page")
	@ReadOnly
	@SaCheckPermission(GisConstants.PERM_LAYER_LIST)
	public R<Page<GisLayer>> page(@RequestParam(defaultValue = "1") long pageNum,
								  @RequestParam(defaultValue = "20") long pageSize,
								  @RequestParam(required = false) String name) {
		moduleService.requireEnabled();
		if (pageNum < 1) {
			throw new ServiceException("页码请从 1 开始");
		}
		if (pageSize < 1 || pageSize > 100) {
			throw new ServiceException("每页条数请选择 1 到 100");
		}
		QueryWrapper q = QueryWrapper.create().select(LIST_COLUMNS).orderBy("id", false);
		if (name != null && !name.isBlank()) {
			q.like("name", escapeLike(name.trim()));
		}
		Page<GisLayer> page = layerMapper.paginate(PageBounds.num(pageNum), PageBounds.size(pageSize), q);
		page.getRecords().forEach(this::stripPayload);
		return R.data(page);
	}

	@GetMapping("/list")
	@SaCheckPermission(value = { GisConstants.PERM_LAYER_LIST, GisConstants.PERM_WORKSPACE }, mode = SaMode.OR)
	public R<List<GisLayer>> list() {
		moduleService.requireEnabled();
		List<GisLayer> rows = layerMapper.selectListByQuery(
			QueryWrapper.create().select(LIST_COLUMNS).eq("status", GisConstants.STATUS_ENABLE).orderBy("id", false));
		// 审计 55：不再截断 200——目录树以本列表为全集做父子组装，静默截断会让超量图层
		// 在工作台里凭空消失且无任何提示；行已剥离大载荷（stripPayload），返回全部启用图层是可接受的元数据量。
		rows.forEach(this::stripPayload);
		return R.data(rows);
	}

	@GetMapping("/detail/{id}")
	@SaCheckPermission(value = { GisConstants.PERM_LAYER_LIST, GisConstants.PERM_WORKSPACE }, mode = SaMode.OR)
	public R<GisLayer> detail(@PathVariable Long id) {
		moduleService.requireEnabled();
		GisLayer row = require(id);
		// 停用图层详情只给有保存权限的管理者（要能打开改回去），只看图层/进工作台的人按不存在处理——
		// 场景叠加与工作台也走这个口子，停用后在这里就断了，几何不再经详情回流
		if (Integer.valueOf(GisConstants.STATUS_DISABLE).equals(row.getStatus())
			&& !cn.dev33.satoken.stp.StpUtil.hasPermission(GisConstants.PERM_LAYER_SAVE)) {
			throw new ServiceException("这个图层未启用。请到图层管理里启用后再使用");
		}
		return R.data(row);
	}

	@PostMapping(value = "/ingest", consumes = MediaType.APPLICATION_JSON_VALUE)
	@SaCheckPermission(value = { GisConstants.PERM_LAYER_SAVE, GisConstants.PERM_WORKSPACE }, mode = SaMode.OR)
	public R<Map<String, Object>> ingest(@RequestBody Object body) {
		moduleService.requireEnabled();
		return R.data(formatService.normalizeUnknown(unwrap(body)));
	}

	/**
	 * 原文入站通道：KML / GPX / WKT / CSV 原文直接作 text/plain 请求体提交，不用先包成 JSON 字符串。
	 * 解析由 {@link com.mugsun.boot.gis.GisTextIngest} 完成，属性值按原文保存，显示时由前端转义。
	 */
	@PostMapping(value = "/ingest", consumes = MediaType.TEXT_PLAIN_VALUE)
	@SaCheckPermission(value = { GisConstants.PERM_LAYER_SAVE, GisConstants.PERM_WORKSPACE }, mode = SaMode.OR)
	public R<Map<String, Object>> ingestText(@RequestBody String raw) {
		moduleService.requireEnabled();
		return R.data(formatService.normalizeUnknown(raw));
	}

	@PostMapping("/submit")
	@SaCheckPermission(GisConstants.PERM_LAYER_SAVE)
	@RepeatSubmit
	public R<GisLayer> submit(@RequestBody Map<String, Object> body) {
		moduleService.requireEnabled();
		if (body == null) {
			throw new ServiceException("请先填写图层名称和数据。用来在列表和地图上区分");
		}
		String name = stringOf(body.get("name"));
		if (name == null || name.isBlank()) {
			throw new ServiceException("请填写图层名称。用来在列表和地图上区分");
		}
		name = name.trim();
		if (name.length() > 128) {
			throw new ServiceException("图层名称请控制在 128 个字以内");
		}
		String remark = stringOf(body.get("remark"));
		remark = remark == null ? "" : remark.trim();
		if (remark.length() > 255) {
			throw new ServiceException("备注请控制在 255 个字以内");
		}
		if (body.get("status") instanceof Number statusNum) {
			int status = statusNum.intValue();
			if (status != 0 && status != 1) {
				throw new ServiceException("状态请选择启用或停用");
			}
		}
		Object payload = body.containsKey("payload") ? body.get("payload") : body.get("dataJson");
		if (payload == null) {
			throw new ServiceException("请先贴上地理数据，或填写服务地址。没有数据就没法在地图上显示");
		}
		String kind = stringOf(body.get("kind"));
		if (kind == null || kind.isBlank()) {
			kind = GisConstants.KIND_VECTOR;
		}
		kind = kind.trim();
		String json;
		Integer featureCount = 0;
		String bbox = null;
		String crs = GisConstants.CRS_WGS84;
		List<String> warnings = List.of();
		if (GisRasterSpec.isRaster(kind) || Gis3dTilesSpec.is3dTiles(kind)) {
			Map<String, Object> spec = Gis3dTilesSpec.is3dTiles(kind)
				? Gis3dTilesSpec.normalize(payload)
				: GisRasterSpec.normalize(kind, payload);
			try {
				json = objectMapper.writeValueAsString(spec);
			} catch (Exception e) {
				throw new ServiceException(GisConstants.MSG_LAYER_INVALID);
			}
		} else {
			if (!GisConstants.KIND_HEATMAP.equals(kind)) {
				kind = GisConstants.KIND_VECTOR;
			}
			Map<String, Object> normalized = formatService.normalizeUnknown(payload);
			// 拓扑警告说明的是「这次保存改了什么」，属于本次操作的回执而非几何数据，
			// 从落库的 FeatureCollection 里摘出来，改由响应 msg 告诉用户
			Object warned = normalized.remove("warnings");
			if (warned instanceof List<?> list && !list.isEmpty()) {
				warnings = list.stream().map(String::valueOf).toList();
			}
			try {
				json = objectMapper.writeValueAsString(normalized);
			} catch (Exception e) {
				throw new ServiceException(GisConstants.MSG_LAYER_INVALID);
			}
			Object countVal = normalized.get("count");
			featureCount = countVal instanceof Number n ? n.intValue() : 0;
			bbox = encodeBbox(normalized.get("bbox"));
		}
		if (json.length() > 200000) {
			throw new ServiceException("图层内容过长。请减少要素后再保存");
		}
		Long id = GisAnalyzeService.parseId(body.get("id"));
		QueryWrapper duplicated = QueryWrapper.create().eq("name", name);
		if (id != null) {
			duplicated.ne("id", id);
		}
		if (layerMapper.selectCountByQuery(duplicated) > 0) {
			throw new ServiceException(I18n.get("已经有叫「{0}」的图层。请换一个名称，或打开原来那个", name));
		}
		boolean creating = id == null;
		GisLayer row;
		if (id != null) {
			row = require(id);
		} else {
			row = new GisLayer();
			row.sanitizeForInsert();
			row.setTenantId(TenantContext.current());
		}
		row.setName(name);
		row.setKind(kind);
		row.setCrs(crs);
		row.setDataJson(json);
		row.setSourceDigest(DigestUtil.sha256Hex(json));
		row.setFeatureDigest(GisFeatureStore.PENDING);
		row.setStyleJson(stringOf(body.get("styleJson")));
		row.setFeatureCount(featureCount);
		row.setBbox(bbox);
		row.setRemark(remark.isEmpty() ? null : remark);
		// 更新未传 status 时保持原值，缺省启用仅适用于新建
		if (body.get("status") instanceof Number s) {
			row.setStatus(s.intValue() == 0 ? GisConstants.STATUS_DISABLE : GisConstants.STATUS_ENABLE);
		} else if (row.getStatus() == null) {
			row.setStatus(GisConstants.STATUS_ENABLE);
		}
		if (row.getId() == null) {
			layerMapper.insertSelective(row);
		} else {
			row.sanitizeForUpdate();
			layerMapper.update(row);
		}
		// 要素行是空间查询的加速副本，同步失败只降级不报错（见 GisFeatureStore）：
		// PostGIS 可用但同步失败时在回执里说清（副本未就绪会回落正文计算）；PostGIS 不可用是预期降级，不提
		int synced = featureStore.sync(row.getId(), row.getTenantId(), row.getKind(), row.getDataJson());
		String syncFailMsg = featureStore.available() && GisFeatureStore.indexable(kind) && synced != featureCount
			? I18n.translate("空间查询副本同步失败，查询会回落到图层正文计算（结果不受影响，可能较慢）")
			: null;
		R<GisLayer> res = R.data(row);
		if (!warnings.isEmpty()) {
			row.setWarnings(warnings);
			res.setMsg(I18n.get("已保存。有 {0} 处几何被自动修好：{1}。请在地图上核对这几处",
				warnings.size(), Sentences.join(warnings.subList(0, Math.min(5, warnings.size())))));
		} else {
			res.setMsg(creating ? "已新增。列表里可以打开，也能叠加到地图" : "已保存。地图会用这份图层");
		}
		if (syncFailMsg != null) {
			res.setMsg(res.getMsg() + " " + syncFailMsg);
		}
		return res;
	}

	@PostMapping("/remove")
	@SaCheckPermission(GisConstants.PERM_LAYER_REMOVE)
	@RepeatSubmit
	public R<Void> remove(@RequestBody List<Long> ids) {
		moduleService.requireEnabled();
		if (ids == null || ids.isEmpty()) {
			throw new ServiceException("请先选择要删除的图层");
		}
		if (ids.size() > 200) {
			throw new ServiceException("单次最多删除 200 个图层，请分批操作");
		}
		if (ids.stream().anyMatch(id -> id == null)) {
			throw new ServiceException("所选图层不存在，请刷新列表后重试");
		}
		List<Long> distinct = ids.stream().distinct().toList();
		long found = layerMapper.selectCountByQuery(QueryWrapper.create().in("id", distinct));
		if (found != distinct.size()) {
			throw new ServiceException("所选图层不存在或已被删除，请刷新列表后重试");
		}
		layerMapper.deleteBatchByIds(distinct);
		distinct.forEach(featureStore::dropLayer);
		return R.success(I18n.get("已删除 {0} 个图层。列表和地图里不会再出现", distinct.size()));
	}

	private GisLayer require(Long id) {
		GisLayer row = layerMapper.selectOneById(id);
		if (row == null) {
			throw new ServiceException("图层不存在，请刷新列表后重试");
		}
		return row;
	}

	private void stripPayload(GisLayer row) {
		row.setDataJson(null);
	}

	private static String escapeLike(String raw) {
		return raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
	}

	private static Object unwrap(Object body) {
		if (body instanceof Map<?, ?> map) {
			if (map.containsKey("payload")) {
				return map.get("payload");
			}
			if (map.containsKey("dataJson")) {
				return map.get("dataJson");
			}
		}
		return body;
	}

	private static String stringOf(Object v) {
		return v == null ? null : String.valueOf(v);
	}

	private String encodeBbox(Object bbox) {
		if (bbox == null) {
			return null;
		}
		try {
			return objectMapper.writeValueAsString(bbox);
		} catch (Exception e) {
			return null;
		}
	}
}
