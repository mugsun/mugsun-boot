package com.mugsun.boot.gis;

import java.util.List;
import java.util.Set;

/**
 * GIS 模块常量：开关键、供应商固定键、权限码、瓦片约束。
 */
public final class GisConstants {

	/** sys_param：模块总开关，默认 true；false 时菜单隐藏、业务接口拒绝 */
	public static final String PARAM_MODULE_ENABLED = com.mugsun.boot.common.module.ModuleSwitch.PARAM_GIS;
	/** sys_param：quantized-mesh 地形服务地址，留空则三维只有平地形，前端地形开关置灰 */
	public static final String PARAM_TERRAIN_URL = "gis.terrain.url";

	public static final String PROVIDER_TIANDITU = "tianditu";
	public static final String PROVIDER_AMAP = "amap";
	public static final String PROVIDER_BAIDU = "baidu";
	public static final String PROVIDER_GOOGLE = "google";
	/** 自定义 XYZ 瓦片（免密钥可用，域名受部署级白名单约束） */
	public static final String PROVIDER_XYZ = "xyz";

	public static final List<String> PROVIDERS = List.of(
		PROVIDER_TIANDITU, PROVIDER_AMAP, PROVIDER_BAIDU, PROVIDER_GOOGLE, PROVIDER_XYZ);

	/** 需要访问密钥的厂商底图（xyz 的密钥可空） */
	public static boolean requiresKey(String provider) {
		return !PROVIDER_XYZ.equals(provider);
	}

	/** 底图样式：矢量 / 影像 / 影像注记 / 矢量注记 */
	public static final String STYLE_VEC = "vec";
	public static final String STYLE_IMG = "img";
	public static final String STYLE_IMG_LABEL = "img_label";
	public static final String STYLE_VEC_LABEL = "vec_label";

	public static final Set<String> STYLES = Set.of(STYLE_VEC, STYLE_IMG, STYLE_IMG_LABEL, STYLE_VEC_LABEL);

	public static final String PERM_WORKSPACE = "gis:workspace:list";
	public static final String PERM_PROVIDER_LIST = "gis:provider:list";
	public static final String PERM_PROVIDER_SAVE = "gis:provider:save";
	public static final String PERM_PROVIDER_REMOVE = "gis:provider:remove";
	public static final String PERM_SCENE_SAVE = "gis:scene:save";
	public static final String PERM_SCENE_REMOVE = "gis:scene:remove";
	public static final String PERM_LAYER_LIST = "gis:layer:list";
	public static final String PERM_LAYER_SAVE = "gis:layer:save";
	public static final String PERM_LAYER_REMOVE = "gis:layer:remove";
	public static final String PERM_SCENE_LIST = "gis:scene:list";
	public static final String PERM_ANALYZE = "gis:analyze:run";
	public static final String PERM_DEMO = "gis:demo:list";

	public static final int SPEC_VERSION = 1;
	public static final String CRS_WGS84 = "EPSG:4326";
	public static final String KIND_VECTOR = "vector";
	public static final String KIND_HEATMAP = "heatmap";
	public static final String KIND_XYZ = "xyz";
	public static final String KIND_WMS = "wms";
	/** 三维切片图层：倾斜摄影 / 模型，数据是 3D Tiles 的 tileset.json */
	public static final String KIND_3DTILES = "3dtiles";
	public static final int FEATURE_MAX = 8000;
	/**
	 * 一次导入 / 保存 / 分析的入参最多这么多个顶点（所有要素的坐标对合计）。2MB 的 GeoJSON 按常见精度约 10 万个点，
	 * 取 20 万不误伤正常数据，只挡住 WKT / CSV 这类每个点只占几个字节的超密输入
	 */
	public static final int VERTEX_MAX = 200_000;
	/** WKT / CSV / KML / GPX 原文最多多少个字符：与全局请求体上限（2MB）一致，从别的入口传进来的原文也一样限 */
	public static final int TEXT_MAX_CHARS = 2 * 1024 * 1024;

	/** 随包发布的示例切片目录（classpath:gis/tileset/<code>），只允许白名单内的 code */
	public static final String TILESET_DEMO_CITY = "demo-city";
	public static final Set<String> TILESETS = Set.of(TILESET_DEMO_CITY);
	public static final String TILESET_ROOT = "gis/tileset/";

	public static final String OP_BUFFER = "buffer";
	public static final String OP_CENTROID = "centroid";
	public static final String OP_BBOX = "bbox";
	public static final String OP_AREA = "area";
	public static final String OP_LENGTH = "length";
	public static final String OP_DISTANCE = "distance";
	public static final String OP_INTERSECTS = "intersects";
	public static final String OP_CONTAINS = "contains";
	public static final String OP_UNION = "union";
	public static final String OP_DIFFERENCE = "difference";
	public static final String OP_SIMPLIFY = "simplify";
	public static final String OP_CONVEX_HULL = "convexHull";

	public static final java.util.Set<String> ANALYZE_OPS = java.util.Set.of(
		OP_BUFFER, OP_CENTROID, OP_BBOX, OP_AREA, OP_LENGTH, OP_DISTANCE,
		OP_INTERSECTS, OP_CONTAINS, OP_UNION, OP_DIFFERENCE, OP_SIMPLIFY, OP_CONVEX_HULL);

	public static final double BUFFER_DEFAULT_M = 500d;
	public static final double SIMPLIFY_DEFAULT = 0.0001d;
	public static final int BUFFER_MAX_M = 200_000;

	/** 空间查询：一次最多回多少要素，防止把整层捞成一个响应 */
	public static final int SPATIAL_LIMIT_DEFAULT = 1000;
	public static final int SPATIAL_LIMIT_MAX = 5000;
	/** 半径查询上限，与缓冲一致 */
	public static final int RADIUS_MAX_M = BUFFER_MAX_M;
	/** 下沉数据库执行 / 回落 Java 内存执行，随查询结果一起回前端，便于定位性能问题 */
	public static final String ENGINE_POSTGIS = "postgis";
	public static final String ENGINE_JAVA = "java";
	/** 矢量瓦片：MVT 坐标范围与缓冲，取 Mapbox 默认值 */
	public static final int MVT_EXTENT = 4096;
	public static final int MVT_BUFFER = 64;
	public static final String MVT_LAYER_NAME = "features";
	public static final String MVT_CONTENT_TYPE = "application/vnd.mapbox-vector-tile";

	public static final int STATUS_ENABLE = 1;
	public static final int STATUS_DISABLE = 0;

	public static final int TILE_MIN_Z = 1;
	public static final int TILE_MAX_Z = 18;

	public static final String MSG_DISABLED = "地理信息模块未启用";
	public static final String MSG_PROVIDER_UNKNOWN = "未知底图供应商";
	public static final String MSG_XYZ_NO_SEARCH = "自定义瓦片底图不提供地名检索，请切换到天地图、高德、百度或谷歌后再搜索";
	public static final String MSG_XYZ_DISABLED = "自定义瓦片底图未启用：部署配置 mugsun.gis.xyz.allowed-hosts 为空";
	public static final String MSG_PROVIDER_KEY = "请先配置该底图的访问密钥";
	public static final String MSG_SCENE_MISSING = "场景不存在，请刷新列表后重试";
	public static final String MSG_JSON_INVALID = "场景配置不是合法内容。请回到地图里重新保存";
	public static final String MSG_SEARCH_NO_KEY = "请先配置并启用底图密钥后再使用地名搜索";
	public static final String MSG_SEARCH_PROVIDER = "请指定底图供应商";
	public static final String MSG_SEARCH_KEYWORD = "请输入 2～64 个字的检索词";
	public static final String MSG_SEARCH_UPSTREAM = "地名检索暂时不可用，请稍后重试";
	public static final String MSG_LAYER_MISSING = "图层不存在";
	public static final String MSG_LAYER_EMPTY = "没有可识别的地理要素（需要 GeoJSON 或含经纬度的记录）";
	public static final String MSG_LAYER_INVALID = "图层数据不是合法 JSON";
	public static final String MSG_LAYER_TOO_MANY = "单图层最多 8000 个要素";
	public static final String MSG_LAYER_TOO_MANY_VERTICES = "一次最多 20 万个顶点（这次有 {0} 个），请拆成几批，或先抽稀几何";
	public static final String MSG_TEXT_TOO_LARGE = "原文超过 2MB，请拆成几个文件分别导入";
	public static final String MSG_ENGINE_JAVA_FORBIDDEN = "engine=java 只给平台管理员做诊断对比用";
	public static final String MSG_LAYER_NAME = "请填写图层名称";
	public static final String MSG_ANALYZE_OP = "不支持的空间运算";
	public static final String MSG_ANALYZE_DISTANCE = "请填写缓冲距离（米）";
	/** 米制计算（缓冲 / 距离 / 面积 / 长度）的适用范围：极区阈值（度），与 Web Mercator 显示上限 85.05° 对齐 */
	public static final String MSG_GEODESIC_POLE = "缓冲范围包住了极点，暂不支持输出该缓冲结果，请缩小缓冲距离或在极点附近拆分要素";
	public static final String MSG_GEODESIC_ANTIMERIDIAN = "要素单个部件的经度跨度超过 180°（或缓冲结果绕地球一周），无法确定走向，请先在 180° 经线处拆分要素";
	/** 沿测地线加密的插点预算用完：要素的边太长或太多（例如在两个远点之间来回折返的线） */
	public static final String MSG_GEODESIC_DENSIFY_LIMIT = "这次运算要沿地表加密的点超过 100 万个（要素的边太长或太多），请缩小范围、拆分要素或分批计算";
	public static final String MSG_ANALYZE_OTHER = "该运算需要第二组几何（other）";
	public static final String MSG_ANALYZE_EMPTY = "没有可运算的几何";
	public static final String MSG_RASTER_URL = "栅格图层需要 http(s) 服务地址；XYZ 须含 {z}/{x}/{y}，WMS 须含 layers";
	public static final String MSG_DEMO_MISSING = "没有这个示例";
	public static final String MSG_TILESET_URL = "三维切片图层需要 tileset.json 地址：内置示例填 hosted:<code>，外部数据填 http(s) 链接";
	public static final String MSG_TILESET_MISSING = "没有这个内置三维切片";
	public static final String MSG_SPATIAL_BBOX = "请给出合法的查询范围（minLon/minLat/maxLon/maxLat，minLat 小于 maxLat；minLon 大于 maxLon 表示跨 180° 经线）";
	public static final String MSG_SPATIAL_POINT = "请给出合法的中心点经纬度";
	public static final String MSG_SPATIAL_RADIUS = "半径需在 0～200000 米之间";
	public static final String MSG_SPATIAL_GEOM = "请给出合法的 GeoJSON 几何（geometry 或 Feature）";
	public static final String MSG_SPATIAL_KIND = "只有矢量 / 热力图层支持空间查询";
	public static final String MSG_MVT_UNAVAILABLE = "当前数据库未启用 PostGIS，矢量瓦片不可用（请改用整层 GeoJSON 渲染）";
	public static final String MSG_MVT_PENDING = "图层空间副本尚未就绪，矢量瓦片暂不可用。请使用整层 GeoJSON 渲染";
	public static final String MSG_MVT_ZXY = "瓦片坐标越界";

	/** 拓扑校验：硬错误一律拒收整批并指出第几个要素，避免脏几何进库后查询与分析全错 */
	public static final String MSG_TOPO_COORD_RANGE = "第 {0} 个要素坐标越界（经度须在 -180～180、纬度须在 -90～90）：{1}";
	public static final String MSG_TOPO_COORD_NAN = "第 {0} 个要素坐标不是有效数字";
	/** 启发式识别「含经纬度的记录」时用不到要素序号，单独一条不带序号的提示 */
	public static final String MSG_TOPO_RECORD_RANGE = "记录里的坐标越界（经度须在 -180～180、纬度须在 -90～90）：{0}";
	public static final String MSG_TOPO_DEGENERATE = "第 {0} 个要素几何退化（{1}）";
	public static final String MSG_TOPO_TYPE = "第 {0} 个要素几何类型不支持：{1}";
	public static final String MSG_TOPO_UNFIXABLE = "第 {0} 个要素几何无法修复（自相交且修复后为空）";
	/** 修复类问题不拒收，但要如实回报，不能悄悄改用户的数据 */
	public static final String WARN_TOPO_RING_CLOSED = "第 {0} 个要素的环未闭合，已自动闭合";
	public static final String WARN_TOPO_SELF_INTERSECT = "第 {0} 个要素自相交，已按 OGC 有效性规则修复";
	public static final String WARN_TOPO_POLAR_RFC = "第 {0} 个要素包住极点，已按 RFC 7946 极地切口改写（±180° 接到极点）";

	public static String searchNoKey(String provider) {
		if (PROVIDER_AMAP.equals(provider)) {
			return "请先配置并启用高德密钥";
		}
		if (PROVIDER_TIANDITU.equals(provider)) {
			return "请先配置并启用天地图密钥";
		}
		if (PROVIDER_BAIDU.equals(provider)) {
			return "请先配置并启用百度密钥";
		}
		if (PROVIDER_GOOGLE.equals(provider)) {
			return "请先配置并启用 Google 密钥";
		}
		return MSG_SEARCH_NO_KEY;
	}

	private GisConstants() {
	}
}
