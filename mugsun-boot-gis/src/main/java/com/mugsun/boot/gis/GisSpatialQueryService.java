package com.mugsun.boot.gis;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import tools.jackson.databind.ObjectMapper;
import com.mugsun.boot.gis.entity.GisLayer;
import com.mugsun.core.tool.exception.ServiceException;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.TimeUnit;

/**
 * 高频空间查询：视野范围（bbox）、半径内、与某几何相交、包含、最近邻、缓冲。
 *
 * <p>有 PostGIS 时全部下沉数据库，靠 {@code idx_gis_feature_geom}（GiST）与跨 180° 部分索引
 * {@code idx_gis_feature_wrap}（{@code ST_ShiftLongitude(geom)}）过滤，只把命中要素回给前端；
 * 没有时回落读整层 {@code data_json} 在 Java 侧算——米制结果与 PostGIS 的差异见下文，但要素多了就慢，响应里的
 * {@code engine} 字段会如实标明走了哪条路。
 *
 * <p>米制口径：PostGIS 侧用 {@code geography} 走真实大地距离；Java 侧（半径、最近邻、缓冲）用
 * {@link GisGeodesic} 按要素局部做方位等距投影后在平面上算，距离再用 GeographicLib 在 WGS84 椭球上反算；与 PostGIS
 * geography 对照：缓冲外环顶点距离实测相差 −0.18%～+0.002%（0°–72°、500 m–200 km），88°–89.6° 为 ±0.05%。半径 / 最近邻先按经纬度包络预筛（只多收不漏，越过 ±180° 时拆成两个框），再精算。
 *
 * <p>Java 侧逐要素处理：极区照常计算（极点为原点的投影）；包极点面（累计经度 ±360°）面积 / 缓冲 / 距离走极点 AEQD 与 PolygonArea。
 * 跨 180° 经线的要素按 RFC 7946 逐部件展开后照常计算，缓冲结果越过 180° 时切成 MultiPolygon；
 * 非包极点的缓冲包住极点、或单个部件宽于 180° 算不出时跳过。跳过数写进响应 {@code skipped}，
 * 并按「操作 + 图层」限频记 WARN。
 */
@Service
public class GisSpatialQueryService {

	/** 赤道处每度纬度约 110574 米。预过滤框用这个下限，避免把圆内的点挡在框外。精确距离仍由 geography 判断。 */
	private static final double M_PER_DEG = 110_574d;

	private static final Logger log = LoggerFactory.getLogger(GisSpatialQueryService.class);
	/** 同一「操作 + 图层」的跳过 WARN 至少间隔这么久，其余降为 DEBUG */
	static final long SKIP_WARN_INTERVAL_MS = 60_000L;
	/** WARN 里最多列出的要素 id 数 */
	private static final int SKIP_LOG_IDS = 10;
	private static final Cache<String, Long> LAST_SKIP_WARN = Caffeine.newBuilder()
		.maximumSize(4_096).expireAfterWrite(5, TimeUnit.MINUTES).build();

	private final GisSpatialSupport support;
	private final GisFeatureStore featureStore;
	private final GisGeometryCodec codec;
	private final ObjectMapper objectMapper;

	public GisSpatialQueryService(GisSpatialSupport support, GisFeatureStore featureStore,
								  GisGeometryCodec codec, ObjectMapper objectMapper) {
		this.support = support;
		this.featureStore = featureStore;
		this.codec = codec;
		this.objectMapper = objectMapper;
	}

	// ==================== 对外查询 ====================

	public Map<String, Object> bbox(GisLayer layer, double westLon, double minLat,
									double eastLon, double maxLat, int limit, boolean forceJava) {
		requireIndexable(layer);
		double minLon = wrapLon(westLon);
		double maxLon = wrapLon(eastLon);
		if (!valid(minLon, minLat) || !valid(maxLon, maxLat) || minLon == maxLon || minLat >= maxLat) {
			throw new ServiceException(GisConstants.MSG_SPATIAL_BBOX);
		}
		int cap = clampLimit(limit);
		if (minLon > maxLon) {
			// RFC 7946 §5.2：west > east 表示跨 180° 经线的范围，拆成 [west, 180] 与 [-180, east] 两个框
			if (!forceJava && support.available()) {
				var result = featureStore.readReady(layer, () -> sqlWrapAware(layer, "ST_Intersects",
					"ST_Collect(ST_MakeEnvelope(?, ?, 180, ?, 4326), ST_MakeEnvelope(-180, ?, ?, ?, 4326))",
					new Object[] { minLon, minLat, maxLat, minLat, maxLon, maxLat }, cap));
				if (result != null) {
					return result;
				}
			}
			Geometry east = codec.factory().toGeometry(new org.locationtech.jts.geom.Envelope(minLon, 180d, minLat, maxLat));
			Geometry west = codec.factory().toGeometry(new org.locationtech.jts.geom.Envelope(-180d, maxLon, minLat, maxLat));
			return java(layer, cap, (geom, feat) ->
				GisAntimeridian.intersects(geom, east) || GisAntimeridian.intersects(geom, west) ? 0d : null);
		}
		if (!forceJava && support.available()) {
			var result = featureStore.readReady(layer, () -> sqlWrapAware(layer, "ST_Intersects", "ST_MakeEnvelope(?, ?, ?, ?, 4326)",
				new Object[] { minLon, minLat, maxLon, maxLat }, cap));
			if (result != null) {
				return result;
			}
		}
		Geometry box = codec.factory().toGeometry(
			new org.locationtech.jts.geom.Envelope(minLon, maxLon, minLat, maxLat));
		return java(layer, cap, (geom, feat) -> GisAntimeridian.intersects(geom, box) ? 0d : null);
	}

	public Map<String, Object> radius(GisLayer layer, double lon, double lat, double meters,
									  int limit, boolean forceJava) {
		try (GisGeodesic.DensifyScope budget = GisGeodesic.densifyBudget()) {
			return radiusQuery(layer, lon, lat, meters, limit, forceJava);
		}
	}

	private Map<String, Object> radiusQuery(GisLayer layer, double lon, double lat, double meters,
											int limit, boolean forceJava) {
		requireIndexable(layer);
		lon = wrapLon(lon);
		final double lonF = lon;
		if (!valid(lon, lat)) {
			throw new ServiceException(GisConstants.MSG_SPATIAL_POINT);
		}
		if (!Double.isFinite(meters) || meters <= 0 || meters > GisConstants.RADIUS_MAX_M) {
			throw new ServiceException(GisConstants.MSG_SPATIAL_RADIUS);
		}
		int cap = clampLimit(limit);
		if (!forceJava && support.available()) {
			// 先用包围盒收窄（走 GiST），再用 geography 精确判距；只有后者是准的，前者只为提速。
			// 预筛框越过 ±180° 时拆成多个框。跨 180° 行（wraps_antimeridian）走 ShiftLongitude 部分索引，
			// 非跨行显式排除，避免世界宽包络误进普通 GiST 支。
			List<Envelope> pre = GisGeodesic.looseEnvelopes(lon, lat, meters);
			StringBuilder where = new StringBuilder(" AND ((");
			List<Object> args = new ArrayList<>();
			where.append("NOT wraps_antimeridian AND (");
			for (int i = 0; i < pre.size(); i++) {
				if (i > 0) {
					where.append(" OR ");
				}
				Envelope e = pre.get(i);
				where.append("geom && ST_MakeEnvelope(?, ?, ?, ?, 4326)");
				args.addAll(List.of(e.getMinX(), e.getMinY(), e.getMaxX(), e.getMaxY()));
			}
			where.append(") OR (wraps_antimeridian AND (");
			for (int i = 0; i < pre.size(); i++) {
				if (i > 0) {
					where.append(" OR ");
				}
				Envelope e = pre.get(i);
				where.append("ST_ShiftLongitude(geom) && ST_MakeEnvelope(?, ?, ?, ?, 4326)")
					.append(" OR ST_ShiftLongitude(geom) && ST_MakeEnvelope(?, ?, ?, ?, 4326)");
				args.addAll(List.of(e.getMinX(), e.getMinY(), e.getMaxX(), e.getMaxY(),
					e.getMinX() + 360d, e.getMinY(), e.getMaxX() + 360d, e.getMaxY()));
			}
			where.append(")))) AND ST_DWithin(geom::geography, ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography, ?)");
			args.addAll(List.of(lon, lat, meters));
			var result = featureStore.readReady(layer, () -> sql(layer, where.toString(), args.toArray(),
				"ST_Distance(geom::geography, ST_SetSRID(ST_MakePoint(" + lonF + ", " + lat + "), 4326)::geography)",
				cap));
			if (result != null) {
				return result;
			}
		}
		List<Envelope> boxes = GisGeodesic.looseEnvelopes(lon, lat, meters);
		Skips skips = new Skips();
		Map<String, Object> out = java(layer, cap, (geom, feat) -> {
			Envelope env = geom.getEnvelopeInternal();
			// 存量跨 180° 要素的平面包络不能代表实际范围，跳过包络预筛直接精算
			if (boxes.stream().noneMatch(b -> b.intersects(env)) && !GisAntimeridian.wraps(geom)) {
				return null;
			}
			double d = GisGeodesic.distanceLenient(geom, lonF, lat);
			if (Double.isNaN(d)) {
				skips.add(feat);
				return null;
			}
			return d <= meters ? d : null;
		});
		return skips.finish(out, "radius", layer);
	}

	public Map<String, Object> intersects(GisLayer layer, Object geometry, int limit, boolean forceJava) {
		requireIndexable(layer);
		Map<?, ?> geomMap = geometryOf(geometry);
		int cap = clampLimit(limit);
		if (!forceJava && support.available()) {
			var result = featureStore.readReady(layer, () -> sqlWrapAware(layer, "ST_Intersects", "ST_SetSRID(ST_GeomFromGeoJSON(?), 4326)",
				new Object[] { writeJson(geomMap) }, cap));
			if (result != null) {
				return result;
			}
		}
		Geometry other = codec.fromGeometry(geomMap);
		if (other == null || other.isEmpty()) {
			throw new ServiceException(GisConstants.MSG_SPATIAL_GEOM);
		}
		return java(layer, cap, (geom, feat) -> GisAntimeridian.intersects(geom, other) ? 0d : null);
	}

	public Map<String, Object> nearest(GisLayer layer, double lon, double lat, int limit, boolean forceJava) {
		try (GisGeodesic.DensifyScope budget = GisGeodesic.densifyBudget()) {
			return nearestQuery(layer, lon, lat, limit, forceJava);
		}
	}

	private Map<String, Object> nearestQuery(GisLayer layer, double lon, double lat, int limit, boolean forceJava) {
		requireIndexable(layer);
		lon = wrapLon(lon);
		final double lonF = lon;
		if (!valid(lon, lat)) {
			throw new ServiceException(GisConstants.MSG_SPATIAL_POINT);
		}
		int cap = clampLimit(limit);
		if (!forceJava && support.available()) {
			// <-> 是 GiST 的 KNN 算子，但按经纬度平面距离出序，与地面距离不一致（高纬、跨 180°）。
			// 按 PostGIS 手册 geometry_distance_knn 的做法：先用 <-> 多取候选（手册示例取 10 倍：100 个候选出前 10），
			// 再按 geography 距离重排。候选另外并上：查询点平移 ±360 后的 KNN（180° 对岸的普通要素），
			// 以及库里存的跨 180° 要素（平面距离不能代表实际远近）
			int candidates = knnCandidates(cap);
			String point = "ST_SetSRID(ST_MakePoint(" + lon + ", " + lat + "), 4326)";
			String mirror = "ST_SetSRID(ST_MakePoint(" + (lon > 0 ? lon - 360d : lon + 360d) + ", " + lat + "), 4326)";
			String scope = "FROM gis_feature WHERE layer_id = ? AND is_deleted = 0";
			String where = " AND id IN ("
				+ "SELECT id FROM (SELECT id " + scope + " AND NOT wraps_antimeridian ORDER BY geom <-> " + point + " LIMIT ?) k1"
				+ " UNION SELECT id FROM (SELECT id " + scope + " AND NOT wraps_antimeridian ORDER BY geom <-> " + mirror + " LIMIT ?) k2"
				+ " UNION SELECT id " + scope + WIDE + ")";
			var result = featureStore.readReady(layer, () -> sql(layer, where,
				new Object[] { layer.getId(), candidates, layer.getId(), candidates, layer.getId() },
				"ST_Distance(geom::geography, " + point + "::geography)",
				cap, " ORDER BY meters"));
			if (result != null) {
				return result;
			}
		}
		Skips skips = new Skips();
		// 包络预筛：已有 cap 个候选时，纬度差下限都比第 cap 近的还远的要素直接跳过，不做精算
		PriorityQueue<Double> best = new PriorityQueue<>(Comparator.reverseOrder());
		Map<String, Object> out = java(layer, Integer.MAX_VALUE, (geom, feat) -> {
			if (best.size() >= cap && GisGeodesic.lowerBound(geom.getEnvelopeInternal(), lat) > best.peek()) {
				return null;
			}
			double d = GisGeodesic.distanceLenient(geom, lonF, lat);
			if (Double.isNaN(d)) {
				skips.add(feat);
				return null;
			}
			best.offer(d);
			if (best.size() > cap) {
				best.poll();
			}
			return d;
		});
		@SuppressWarnings("unchecked")
		List<Map<String, Object>> feats = (List<Map<String, Object>>) out.get("features");
		feats.sort(Comparator.comparingDouble(f -> distanceOf(f)));
		if (feats.size() > cap) {
			out.put("features", new ArrayList<>(feats.subList(0, cap)));
		}
		out.put("count", ((List<?>) out.get("features")).size());
		return skips.finish(out, "nearest", layer);
	}

	/**
	 * 包含给定几何的要素（点落在多边形内、子区划落在上级区划内等）。
	 * 语义是逐要素 {@code ST_Contains(geom, probe)}，不是整层并集再判一次。
	 */
	public Map<String, Object> contains(GisLayer layer, Object geometry, int limit, boolean forceJava) {
		requireIndexable(layer);
		Map<?, ?> geomMap = geometryOf(geometry);
		int cap = clampLimit(limit);
		if (!forceJava && support.available()) {
			var result = featureStore.readReady(layer, () -> sqlWrapAware(layer, "ST_Contains", "ST_SetSRID(ST_GeomFromGeoJSON(?), 4326)",
				new Object[] { writeJson(geomMap) }, cap));
			if (result != null) {
				return result;
			}
		}
		Geometry other = codec.fromGeometry(geomMap);
		if (other == null || other.isEmpty()) {
			throw new ServiceException(GisConstants.MSG_SPATIAL_GEOM);
		}
		return java(layer, cap, (geom, feat) -> GisAntimeridian.contains(geom, other) ? 0d : null);
	}

	/**
	 * 对图层每个要素做米制缓冲，回缓冲后的几何（不是「缓冲区内的原要素」——那是 {@link #radius}）。
	 * 默认带 limit，避免万级图层一次吐出整层多边形把前端和带宽打爆。
	 */
	public Map<String, Object> buffer(GisLayer layer, double meters, int limit, boolean forceJava) {
		try (GisGeodesic.DensifyScope budget = GisGeodesic.densifyBudget()) {
			return bufferQuery(layer, meters, limit, forceJava);
		}
	}

	private Map<String, Object> bufferQuery(GisLayer layer, double meters, int limit, boolean forceJava) {
		requireIndexable(layer);
		if (!Double.isFinite(meters) || meters <= 0 || meters > GisConstants.BUFFER_MAX_M) {
			throw new ServiceException(GisConstants.MSG_ANALYZE_DISTANCE);
		}
		int cap = clampLimit(limit);
		if (!forceJava && support.available()) {
			var result = featureStore.readReady(layer, () -> sqlBuffer(layer, meters, cap));
			if (result != null) {
				return result;
			}
		}
		List<Map<String, Object>> feats = new ArrayList<>();
		Skips skips = new Skips();
		for (Map<?, ?> feat : features(layer)) {
			Object geomRaw = feat.get("geometry");
			if (!(geomRaw instanceof Map<?, ?> geomMap)) {
				continue;
			}
			Geometry geom;
			try {
				geom = codec.fromGeometry(geomMap);
			} catch (Exception e) {
				continue;
			}
			if (geom == null || geom.isEmpty()) {
				continue;
			}
			Geometry buf = GisGeodesic.tryBuffer(geom, meters);
			if (buf == null) {
				skips.add(feat);
				continue;
			}
			if (buf.isEmpty()) {
				continue;
			}
			Map<String, Object> props = new LinkedHashMap<>();
			if (feat.get("properties") instanceof Map<?, ?> p) {
				p.forEach((k, v) -> props.put(String.valueOf(k), v));
			}
			props.put("bufferMeters", meters);
			feats.add(codec.toFeature(buf, props,
				feat.get("id") == null ? null : String.valueOf(feat.get("id"))));
			if (feats.size() >= cap) {
				break;
			}
		}
		return skips.finish(collection(feats, GisConstants.ENGINE_JAVA, cap), "buffer", layer);
	}

	/** 一次查询里因极区 / 跨 180° 被跳过的要素：计数 + 前几个 id，结束时写进响应并限频记 WARN */
	static final class Skips {

		private int count;
		private final List<String> ids = new ArrayList<>();

		void add(Map<?, ?> feat) {
			count++;
			if (ids.size() < SKIP_LOG_IDS) {
				Object id = feat.get("id");
				if (id == null && feat.get("properties") instanceof Map<?, ?> p) {
					id = p.get("id");
				}
				ids.add(String.valueOf(id));
			}
		}

		Map<String, Object> finish(Map<String, Object> out, String op, GisLayer layer) {
			out.put("skipped", count);
			if (count == 0) {
				return out;
			}
			String key = op + ":" + layer.getId();
			long now = System.currentTimeMillis();
			boolean[] warn = {false};
			LAST_SKIP_WARN.asMap().compute(key, (k, last) -> {
				if (last == null || now - last >= SKIP_WARN_INTERVAL_MS) {
					warn[0] = true;
					return now;
				}
				return last;
			});
			String fmt = "GIS {} 跳过极区或跨 180° 经线的要素：layerId={} 数量={} 要素id(前{}个)={}";
			if (warn[0]) {
				log.warn(fmt, op, layer.getId(), count, SKIP_LOG_IDS, ids);
			} else if (log.isDebugEnabled()) {
				log.debug(fmt, op, layer.getId(), count, SKIP_LOG_IDS, ids);
			}
			return out;
		}
	}

	// ==================== 下沉数据库 ====================

	/**
	 * 平面包络宽于 180°、负经度加 360（{@code ST_ShiftLongitude}）后仍宽于 180° 的要素：
	 * 典型是 RFC 极地切口的极冠。geography {@code ST_Buffer} 会丢极冠，缓冲改走 Java 极点 AEQD。
	 */
	static final String AMBIGUOUS = "(ST_XMax(geom) - ST_XMin(geom) > 180"
		+ " AND ST_XMax(ST_ShiftLongitude(geom)) - ST_XMin(ST_ShiftLongitude(geom)) > 180)";

	/** 最近邻 KNN 候选数：结果数的 10 倍（PostGIS 手册 geometry_distance_knn 示例），至少 100、至多 10000 */
	static int knnCandidates(int cap) {
		return (int) Math.min(10_000L, Math.max(100L, cap * 10L));
	}

	/**
	 * 库里存的跨 180° 要素（{@code gis_feature.wraps_antimeridian} 生成列）：
	 * 平面包络宽于 180°、负经度加 360（{@code ST_ShiftLongitude}）后不再宽于 180°。
	 * 与 Java 侧 {@link GisAntimeridian#wraps} 同一判定（GeoTools WrappingProjectionHandler 的「半个地球」启发式），
	 * 极冠这类本来就横跨全经度的面平移后仍宽于 180°，不算。
	 */
	static final String WIDE = " AND wraps_antimeridian";

	private Map<String, Object> sqlBuffer(GisLayer layer, double meters, int cap) {
		// geography ST_Buffer 对极冠会丢掉极点一侧（PostGIS 大圆短边/半地球限制）。
		// 走向无法确定的面改取原几何，在 JVM 里用极点 AEQD 缓冲；其余仍下沉 ST_Buffer
		String select = "SELECT ST_AsGeoJSON(geom) AS raw,"
			+ " CASE WHEN " + AMBIGUOUS + " THEN NULL"
			+ " ELSE ST_AsGeoJSON(ST_Buffer(geom::geography, ?)::geometry) END AS geom,"
			+ " props_json, id"
			+ " FROM gis_feature WHERE layer_id = ? AND is_deleted = 0 LIMIT ?";
		List<Map<String, Object>> feats = new ArrayList<>();
		Skips sqlSkips = new Skips();
		support.jdbc().query(select, rs -> {
			String geomJson = rs.getString("geom");
			Map<String, Object> props = readProps(rs.getString("props_json"));
			props.put("bufferMeters", meters);
			Map<String, Object> feat = new LinkedHashMap<>();
			feat.put("type", "Feature");
			feat.put("properties", props);
			if (geomJson != null) {
				feat.put("geometry", readJson(geomJson));
				feats.add(feat);
				return;
			}
			// 极冠：Java 极点 AEQD 缓冲
			String rawJson = rs.getString("raw");
			if (rawJson == null) {
				sqlSkips.add(Map.of("id", rs.getString("id")));
				return;
			}
			try {
				@SuppressWarnings("unchecked")
				Map<String, Object> rawMap = (Map<String, Object>) readJson(rawJson);
				Geometry raw = codec.fromGeometry(rawMap);
				Geometry buf = GisGeodesic.tryBuffer(raw, meters);
				if (buf == null || buf.isEmpty()) {
					sqlSkips.add(Map.of("id", rs.getString("id")));
					return;
				}
				feat.put("geometry", codec.toGeometry(buf));
				feats.add(feat);
			} catch (GisGeodesic.DensifyLimitException tooMany) {
				throw tooMany;
			} catch (RuntimeException ex) {
				sqlSkips.add(Map.of("id", rs.getString("id")));
			}
		}, meters, layer.getId(), cap);
		return sqlSkips.finish(collection(feats, GisConstants.ENGINE_POSTGIS, cap), "buffer", layer);
	}

	/**
	 * 与查询几何 G 做谓词判断，兼顾库里存的跨 180° 要素：
	 * 普通要素 {@code geom && G AND pred(geom, G) AND NOT wraps_antimeridian}；
	 * 跨 180° 要素换到 [0, 360)（{@code ST_ShiftLongitude}），与 G 及 G+360 分别 {@code &&} / pred，
	 * 走部分索引 {@code idx_gis_feature_wrap}。
	 */
	private Map<String, Object> sqlWrapAware(GisLayer layer, String pred, String g, Object[] gArgs, int limit) {
		List<Object> args = new ArrayList<>();
		for (int i = 0; i < WRAP_AWARE_G_COUNT; i++) {
			args.addAll(java.util.Arrays.asList(gArgs));
		}
		return sql(layer, wrapAwareWhere(pred, g), args.toArray(), null, limit);
	}

	/** {@link #wrapAwareWhere} 里 G 出现的次数，参数要重复这么多遍 */
	static final int WRAP_AWARE_G_COUNT = 6;

	static String wrapAwareWhere(String pred, String g) {
		return " AND ((geom && " + g + " AND " + pred + "(geom, " + g + ") AND NOT wraps_antimeridian)"
			+ " OR (wraps_antimeridian"
			+ " AND (ST_ShiftLongitude(geom) && " + g
			+ " OR ST_ShiftLongitude(geom) && ST_Translate(" + g + ", 360, 0))"
			+ " AND (" + pred + "(ST_ShiftLongitude(geom), " + g + ")"
			+ " OR " + pred + "(ST_ShiftLongitude(geom), ST_Translate(" + g + ", 360, 0)))))";
	}

	private Map<String, Object> sql(GisLayer layer, String where, Object[] args, String distanceExpr, int limit) {
		return sql(layer, where, args, distanceExpr, limit, "");
	}

	private Map<String, Object> sql(GisLayer layer, String where, Object[] args,
									String distanceExpr, int limit, String orderBy) {
		String select = "SELECT ST_AsGeoJSON(geom) AS geom, props_json"
			+ (distanceExpr == null ? "" : ", " + distanceExpr + " AS meters")
			+ " FROM gis_feature WHERE layer_id = ? AND is_deleted = 0" + where + orderBy + " LIMIT ?";
		Object[] full = new Object[args.length + 2];
		full[0] = layer.getId();
		System.arraycopy(args, 0, full, 1, args.length);
		full[full.length - 1] = limit;

		List<Map<String, Object>> feats = new ArrayList<>();
		support.jdbc().query(select, rs -> {
			Map<String, Object> props = readProps(rs.getString("props_json"));
			if (distanceExpr != null) {
				props.put("meters", round(rs.getDouble("meters")));
			}
			Map<String, Object> feat = new LinkedHashMap<>();
			feat.put("type", "Feature");
			feat.put("geometry", readJson(rs.getString("geom")));
			feat.put("properties", props);
			feats.add(feat);
		}, full);
		return collection(feats, GisConstants.ENGINE_POSTGIS, limit);
	}

	// ==================== 回落 Java 侧 ====================

	/** 判定器返回 null 表示不命中，返回距离（米）表示命中；bbox / 相交这类没有距离概念的回 0 */
	private interface Hit {
		Double test(Geometry geom, Map<?, ?> feature);
	}

	private Map<String, Object> java(GisLayer layer, int limit, Hit hit) {
		List<Map<String, Object>> feats = new ArrayList<>();
		for (Map<?, ?> feat : features(layer)) {
			Object geomRaw = feat.get("geometry");
			if (!(geomRaw instanceof Map<?, ?> geomMap)) {
				continue;
			}
			Geometry geom;
			try {
				geom = codec.fromGeometry(geomMap);
			} catch (Exception e) {
				continue;
			}
			if (geom == null || geom.isEmpty()) {
				continue;
			}
			Double meters = hit.test(geom, feat);
			if (meters == null) {
				continue;
			}
			Map<String, Object> props = new LinkedHashMap<>();
			if (feat.get("properties") instanceof Map<?, ?> p) {
				p.forEach((k, v) -> props.put(String.valueOf(k), v));
			}
			props.put("meters", round(meters));
			Map<String, Object> out = new LinkedHashMap<>();
			out.put("type", "Feature");
			out.put("geometry", geomMap);
			out.put("properties", props);
			feats.add(out);
			if (feats.size() >= limit) {
				break;
			}
		}
		return collection(feats, GisConstants.ENGINE_JAVA, limit);
	}

	private List<Map<?, ?>> features(GisLayer layer) {
		List<Map<?, ?>> out = new ArrayList<>();
		String json = layer.getDataJson();
		if (json == null || json.isBlank()) {
			return out;
		}
		try {
			Map<?, ?> collection = objectMapper.readValue(json, Map.class);
			if (collection.get("features") instanceof List<?> list) {
				for (Object item : list) {
					if (item instanceof Map<?, ?> feat) {
						out.add(feat);
					}
				}
			}
		} catch (Exception e) {
			throw new ServiceException(GisConstants.MSG_LAYER_INVALID);
		}
		return out;
	}

	// ==================== 杂项 ====================

	private static void requireIndexable(GisLayer layer) {
		if (!GisFeatureStore.indexable(layer.getKind())) {
			throw new ServiceException(GisConstants.MSG_SPATIAL_KIND);
		}
	}

	private static Map<String, Object> collection(List<Map<String, Object>> feats, String engine, int limit) {
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("type", "FeatureCollection");
		out.put("features", feats);
		out.put("count", feats.size());
		out.put("engine", engine);
		out.put("truncated", limit != Integer.MAX_VALUE && feats.size() >= limit);
		return out;
	}

	private Map<?, ?> geometryOf(Object raw) {
		Object src = raw;
		if (src instanceof Map<?, ?> map && map.get("geometry") instanceof Map<?, ?> inner) {
			src = inner;
		}
		if (src instanceof Map<?, ?> map && map.get("type") != null && map.get("coordinates") != null) {
			// 先走 JTS 几何解析与经纬度范围校验，防止畸形/NaN/越界几何穿透进 PostGIS 抛原生 500
			Geometry parsed = codec.fromGeometry(map);
			if (parsed == null || parsed.isEmpty()) {
				throw new ServiceException(GisConstants.MSG_SPATIAL_GEOM);
			}
			for (org.locationtech.jts.geom.Coordinate c : parsed.getCoordinates()) {
				if (!Double.isFinite(c.x) || !Double.isFinite(c.y)
					|| c.x < -540d || c.x > 540d || c.y < -90d || c.y > 90d) {
					throw new ServiceException(GisConstants.MSG_SPATIAL_GEOM);
				}
			}
			if (parsed.getNumPoints() > GisConstants.VERTEX_MAX) {
				throw new ServiceException(GisConstants.MSG_SPATIAL_GEOM);
			}
			return map;
		}
		throw new ServiceException(GisConstants.MSG_SPATIAL_GEOM);
	}

	private String writeJson(Object value) {
		try {
			return objectMapper.writeValueAsString(value);
		} catch (Exception e) {
			throw new ServiceException(GisConstants.MSG_SPATIAL_GEOM);
		}
	}

	private Object readJson(String json) {
		try {
			return objectMapper.readValue(json, Map.class);
		} catch (Exception e) {
			return null;
		}
	}

	private Map<String, Object> readProps(String json) {
		Map<String, Object> props = new LinkedHashMap<>();
		if (json == null || json.isBlank()) {
			return props;
		}
		try {
			Map<?, ?> parsed = objectMapper.readValue(json, Map.class);
			parsed.forEach((k, v) -> props.put(String.valueOf(k), v));
		} catch (Exception ignored) {
			// 属性坏了不影响几何返回
		}
		return props;
	}

	private static double distanceOf(Map<String, Object> feature) {
		if (feature.get("properties") instanceof Map<?, ?> props
			&& props.get("meters") instanceof Number n) {
			return n.doubleValue();
		}
		return Double.MAX_VALUE;
	}

	private static boolean valid(double lon, double lat) {
		return Double.isFinite(lon) && Double.isFinite(lat)
			&& lon >= -180 && lon <= 180 && lat >= -90 && lat <= 90;
	}

	/** 经度归一到 [-180, 180]（审计 53）：前端地图展开坐标（如 190）与同一地点的 -170 等价，先归一再校验与查询；拒绝 NaN/Infinity/墨卡托米级错乱坐标 */
	static double wrapLon(double lon) {
		if (!Double.isFinite(lon) || Math.abs(lon) > 540d) {
			return Double.NaN;
		}
		double x = lon - Math.floor((lon + 180d) / 360d) * 360d;
		return x > 180d ? x - 360d : x;
	}

	private static int clampLimit(int limit) {
		if (limit <= 0) {
			return GisConstants.SPATIAL_LIMIT_DEFAULT;
		}
		return Math.min(limit, GisConstants.SPATIAL_LIMIT_MAX);
	}

	private static double round(double meters) {
		return Math.round(meters * 100d) / 100d;
	}
}
