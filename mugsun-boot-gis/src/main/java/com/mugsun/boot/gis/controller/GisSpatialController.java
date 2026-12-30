package com.mugsun.boot.gis.controller;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.annotation.SaCheckPermission;
import cn.dev33.satoken.annotation.SaMode;
import com.mugsun.boot.gis.GisAnalyzeService;
import com.mugsun.boot.gis.GisConstants;
import com.mugsun.boot.gis.GisFeatureStore;
import com.mugsun.boot.gis.GisModuleService;
import com.mugsun.boot.gis.GisSpatialQueryService;
import com.mugsun.boot.gis.GisSpatialSupport;
import com.mugsun.boot.gis.GisVectorTileService;
import com.mugsun.boot.gis.entity.GisLayer;
import com.mugsun.boot.gis.mapper.GisLayerMapper;
import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 空间查询与矢量瓦片。图层一律先按 id 查出来（走 mapper，继承租户与逻辑删除规则），
 * 再拿 layer_id 查要素行，避免原生 SQL 绕过租户隔离。
 */
@RestController
@RequestMapping("/system/gis/spatial")
@SaCheckLogin
public class GisSpatialController {

	/** 瓦片轻量投影列（剥离 data_json 大字段，热路径零 TOAST 读取） */
	private static final String[] TILE_META_COLUMNS = {
		"id", "tenant_id", "kind", "feature_count", "source_digest", "feature_digest", "status"
	};

	private final GisModuleService moduleService;
	private final GisLayerMapper layerMapper;
	private final GisSpatialQueryService queryService;
	private final GisVectorTileService tileService;
	private final GisSpatialSupport support;
	private final GisFeatureStore featureStore;

	public GisSpatialController(GisModuleService moduleService, GisLayerMapper layerMapper,
								GisSpatialQueryService queryService, GisVectorTileService tileService,
								GisSpatialSupport support, GisFeatureStore featureStore) {
		this.moduleService = moduleService;
		this.layerMapper = layerMapper;
		this.queryService = queryService;
		this.tileService = tileService;
		this.support = support;
		this.featureStore = featureStore;
	}

	/** 能力探测：前端据此决定走矢量瓦片还是整层 GeoJSON */
	@GetMapping("/status")
	@SaCheckPermission(value = { GisConstants.PERM_LAYER_LIST, GisConstants.PERM_WORKSPACE }, mode = SaMode.OR)
	public R<Map<String, Object>> status() {
		moduleService.requireEnabled();
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("postgis", support.available());
		out.put("mvt", tileService.available());
		out.put("limitMax", GisConstants.SPATIAL_LIMIT_MAX);
		return R.data(out);
	}

	/**
	 * 要素行对账：要素表只是 data_json 的加速副本，同步失败只记日志，所以得能主动查漂移。
	 * 单独端点而不是并进 /status——这查询要扫图层表，不该每次开页都跑。
	 */
	@GetMapping("/drift")
	@SaCheckPermission(value = { GisConstants.PERM_LAYER_LIST, GisConstants.PERM_WORKSPACE }, mode = SaMode.OR)
	public R<Map<String, Object>> drift(@RequestParam(required = false, defaultValue = "0") int limit) {
		moduleService.requireEnabled();
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("postgis", support.available());
		java.util.List<Map<String, Object>> rows = featureStore.drift(limit);
		out.put("count", rows.size());
		out.put("layers", rows);
		return R.data(out);
	}

	/** 视野范围内的要素：前端拖图/缩放后传当前 extent */
	@GetMapping("/bbox")
	@SaCheckPermission(value = { GisConstants.PERM_LAYER_LIST, GisConstants.PERM_WORKSPACE }, mode = SaMode.OR)
	public R<Map<String, Object>> bbox(@RequestParam Long layerId,
									   @RequestParam double minLon, @RequestParam double minLat,
									   @RequestParam double maxLon, @RequestParam double maxLat,
									   @RequestParam(required = false, defaultValue = "0") int limit,
									   @RequestParam(required = false) String engine) {
		moduleService.requireEnabled();
		boolean java = forceJava(engine);
		return R.data(queryService.bbox(require(layerId), minLon, minLat, maxLon, maxLat, limit, java));
	}

	/** 半径内的要素，距离以米计，结果 properties 带 meters */
	@GetMapping("/radius")
	@SaCheckPermission(value = { GisConstants.PERM_LAYER_LIST, GisConstants.PERM_WORKSPACE }, mode = SaMode.OR)
	public R<Map<String, Object>> radius(@RequestParam Long layerId,
										 @RequestParam double lon, @RequestParam double lat,
										 @RequestParam double meters,
										 @RequestParam(required = false, defaultValue = "0") int limit,
										 @RequestParam(required = false) String engine) {
		moduleService.requireEnabled();
		boolean java = forceJava(engine);
		return R.data(queryService.radius(require(layerId), lon, lat, meters, limit, java));
	}

	/**
	 * 与给定几何相交的要素（圈选、行政区筛选都走这个）。
	 *
	 * <p>layerId 用 {@link GisAnalyzeService#parseId} 解析而不是直接当 Number 取：雪花 ID 有 18 位，
	 * 超过 JS 的安全整数范围，浏览器端只能以字符串传，当数字收会静默丢精度变成「图层不存在」。
	 */
	@PostMapping("/intersects")
	@SaCheckPermission(value = { GisConstants.PERM_LAYER_LIST, GisConstants.PERM_WORKSPACE }, mode = SaMode.OR)
	public R<Map<String, Object>> intersects(@RequestBody Map<String, Object> body) {
		moduleService.requireEnabled();
		boolean java = forceJava(body.get("engine"));
		Long layerId = GisAnalyzeService.parseId(body.get("layerId"));
		int limit = body.get("limit") instanceof Number n ? n.intValue() : 0;
		return R.data(queryService.intersects(require(layerId), body.get("geometry"), limit, java));
	}

	/** 最近邻：按距离升序回最近的若干要素 */
	@GetMapping("/nearest")
	@SaCheckPermission(value = { GisConstants.PERM_LAYER_LIST, GisConstants.PERM_WORKSPACE }, mode = SaMode.OR)
	public R<Map<String, Object>> nearest(@RequestParam Long layerId,
										  @RequestParam double lon, @RequestParam double lat,
										  @RequestParam(required = false, defaultValue = "10") int limit,
										  @RequestParam(required = false) String engine) {
		moduleService.requireEnabled();
		boolean java = forceJava(engine);
		return R.data(queryService.nearest(require(layerId), lon, lat, limit, java));
	}

	/**
	 * 包含给定几何的要素。layerId 同样按字符串解析，避免雪花 ID 丢精度。
	 */
	@PostMapping("/contains")
	@SaCheckPermission(value = { GisConstants.PERM_LAYER_LIST, GisConstants.PERM_WORKSPACE }, mode = SaMode.OR)
	public R<Map<String, Object>> contains(@RequestBody Map<String, Object> body) {
		moduleService.requireEnabled();
		boolean java = forceJava(body.get("engine"));
		Long layerId = GisAnalyzeService.parseId(body.get("layerId"));
		int limit = body.get("limit") instanceof Number n ? n.intValue() : 0;
		return R.data(queryService.contains(require(layerId), body.get("geometry"), limit, java));
	}

	/**
	 * 对图层要素做米制缓冲，回缓冲后的几何。默认带 limit，防止万级图层一次吐整层。
	 */
	@PostMapping("/buffer")
	@SaCheckPermission(value = { GisConstants.PERM_LAYER_LIST, GisConstants.PERM_WORKSPACE }, mode = SaMode.OR)
	public R<Map<String, Object>> buffer(@RequestBody Map<String, Object> body) {
		moduleService.requireEnabled();
		boolean java = forceJava(body.get("engine"));
		Long layerId = GisAnalyzeService.parseId(body.get("layerId"));
		double meters = body.get("distance") instanceof Number n
			? n.doubleValue() : GisConstants.BUFFER_DEFAULT_M;
		int limit = body.get("limit") instanceof Number n ? n.intValue() : 0;
		return R.data(queryService.buffer(require(layerId), meters, limit, java));
	}

	/** 矢量瓦片：application/vnd.mapbox-vector-tile，空瓦片回 0 字节；支持 ETag/304 与 ?v= 版本化长缓存 */
	@GetMapping("/mvt/{layerId}/{z}/{x}/{y}")
	@SaCheckPermission(value = { GisConstants.PERM_LAYER_LIST, GisConstants.PERM_WORKSPACE }, mode = SaMode.OR)
	public ResponseEntity<byte[]> mvt(@PathVariable Long layerId,
									  @PathVariable int z, @PathVariable int x, @PathVariable int y,
									  @RequestParam(required = false) String v,
									  @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch) {
		moduleService.requireEnabled();
		GisVectorTileService.TileResult tile = tileService.tileResponse(requireForTile(layerId), z, x, y, ifNoneMatch);
		String etag = "\"" + tile.digest() + "\"";
		CacheControl cacheControl = (v != null && tile.digest().equals(v.trim()))
			? CacheControl.maxAge(1, TimeUnit.HOURS).cachePrivate()
			: CacheControl.noCache().cachePrivate();
		if (tile.notModified()) {
			return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
				.eTag(etag)
				.cacheControl(cacheControl)
				.build();
		}
		return ResponseEntity.ok()
			.contentType(MediaType.parseMediaType(GisConstants.MVT_CONTENT_TYPE))
			.eTag(etag)
			.cacheControl(cacheControl)
			.body(tile.pbf());
	}

	/** 瓦片专用图层读取：热路径只读元数据投影；仅升级前尚无 feature_digest 的历史行回落加载正文用于惰性回填 */
	private GisLayer requireForTile(Long id) {
		GisLayer row = id == null ? null : layerMapper.selectOneByQuery(
			QueryWrapper.create().select(TILE_META_COLUMNS).eq("id", id));
		if (row == null) {
			throw new ServiceException(GisConstants.MSG_LAYER_MISSING);
		}
		if (Integer.valueOf(GisConstants.STATUS_DISABLE).equals(row.getStatus())) {
			throw new ServiceException("这个图层未启用。请到图层管理里启用后再使用");
		}
		if (row.getFeatureDigest() == null) {
			return require(id);
		}
		return row;
	}

	/**
	 * engine=java 强制走 Java 回落路径，仅供平台管理员诊断与压测对比，不影响默认行为。
	 * 要在 require(layerId) 之前调用：非平台管理员带 engine=java 时先回 403，不先去查图层。
	 */
	private boolean forceJava(Object engine) {
		return moduleService.forceJava(engine);
	}

	private GisLayer require(Long id) {
		GisLayer row = id == null ? null : layerMapper.selectOneById(id);
		if (row == null) {
			throw new ServiceException(GisConstants.MSG_LAYER_MISSING);
		}
		// 停用图层在全部读路径（空间查询、瓦片）拒绝：状态过滤只在列表时，停用后按 id 直调仍读得到几何
		if (Integer.valueOf(GisConstants.STATUS_DISABLE).equals(row.getStatus())) {
			throw new ServiceException("这个图层未启用。请到图层管理里启用后再使用");
		}
		return row;
	}
}
