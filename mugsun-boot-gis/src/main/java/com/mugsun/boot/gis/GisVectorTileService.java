package com.mugsun.boot.gis;

import com.mugsun.boot.gis.entity.GisLayer;
import com.mugsun.core.tool.exception.ServiceException;
import org.springframework.stereotype.Service;

/**
 * 矢量瓦片出图：PostGIS 的 {@code ST_AsMVT} 直接在库里裁瓦片，前端按 z/x/y 取，
 * 万级要素图层不必再把整层 GeoJSON 拉到浏览器。
 *
 * <p>属性以单个 {@code props} 字符串带出（GeoJSON properties 原文），前端自行解析。
 * 这样做是因为 MVT 的属性表要求列固定，而各图层的属性键完全由入站数据决定，没有共同 schema。
 *
 * <p>没有 PostGIS 时本能力直接不可用（返回 501 语义的业务异常），不做 Java 侧模拟——
 * 裁瓦片没有下沉就没有意义，前端应回落到整层 GeoJSON 渲染。
 */
@Service
public class GisVectorTileService {

	/**
	 * 跨 ±180° 要素（wraps_antimeridian）单独走一支：先 ShiftLongitude 把几何在 0..360 空间展开连续，
	 * 再按世界宽度（40075016.88 米）的 -1/0/+1 倍平移出三份拷贝，逐份裁到当前瓦片——
	 * 横跨整个世界宽度的原始几何直接裁会画成横贯每块瓦片的长条（审计 52）。
	 * 平移量取 3857 世界宽常量，与 ST_TileEnvelope 的世界范围一致。
	 */
	private static final String SQL = """
		WITH bounds AS (
			SELECT ST_TileEnvelope(?, ?, ?) AS merc
		), src AS (
			SELECT ST_AsMVTGeom(ST_Transform(f.geom, 3857), bounds.merc, ?, ?, true) AS geom,
			       f.id,
			       f.props_json AS props
			FROM gis_feature f, bounds
			WHERE f.layer_id = ? AND f.is_deleted = 0 AND NOT f.wraps_antimeridian
			  AND f.geom && ST_Transform(bounds.merc, 4326)
		UNION ALL
			SELECT ST_AsMVTGeom(ST_Translate(ST_Transform(ST_ShiftLongitude(f.geom), 3857), s.dx, 0),
bounds.merc, ?, ?, true) AS geom,
			       f.id,
			       f.props_json AS props
			FROM gis_feature f, bounds, (VALUES (-40075016.88), (0.0), (40075016.88)) AS s(dx)
			WHERE f.layer_id = ? AND f.is_deleted = 0 AND f.wraps_antimeridian
		)
		SELECT ST_AsMVT(src, ?, ?, 'geom') FROM src WHERE geom IS NOT NULL
		""";

	private final GisSpatialSupport support;
	private final GisFeatureStore featureStore;

	public GisVectorTileService(GisSpatialSupport support, GisFeatureStore featureStore) {
		this.support = support;
		this.featureStore = featureStore;
	}

	public boolean available() {
		return support.available();
	}

	/** 瓦片结果：notModified=true 时命中 If-None-Match，未触发 ST_AsMVT 渲染 */
	public record TileResult(byte[] pbf, String digest, boolean notModified) {
	}

	/** 返回 protobuf 字节；该瓦片没有要素时返回空数组（前端按空瓦片处理，不要当错误） */
	public byte[] tile(GisLayer layer, int z, int x, int y) {
		return tileResponse(layer, z, x, y, null).pbf();
	}

	/** 返回瓦片与当前副本摘要；命中 If-None-Match 时直接返回 304 语义结果，跳过 ST_AsMVT 渲染 */
	public TileResult tileResponse(GisLayer layer, int z, int x, int y, String ifNoneMatch) {
		if (!support.available()) {
			throw new ServiceException(GisConstants.MSG_MVT_UNAVAILABLE);
		}
		if (!GisFeatureStore.indexable(layer.getKind())) {
			throw new ServiceException(GisConstants.MSG_SPATIAL_KIND);
		}
		if (z < GisConstants.TILE_MIN_Z || z > GisConstants.TILE_MAX_Z) {
			throw new ServiceException(GisConstants.MSG_MVT_ZXY);
		}
		int max = 1 << z;
		if (x < 0 || y < 0 || x >= max || y >= max) {
			throw new ServiceException(GisConstants.MSG_MVT_ZXY);
		}
		GisFeatureStore.ReadyResult<byte[]> result = featureStore.readReadyWithDigest(
			layer, digest -> etagMatches(ifNoneMatch, digest) ? null : render(layer, z, x, y));
		if (result == null) {
			throw new ServiceException(GisConstants.MSG_MVT_PENDING);
		}
		if (result.value() == null) {
			return new TileResult(new byte[0], result.digest(), true);
		}
		return new TileResult(result.value(), result.digest(), false);
	}

	/** RFC 9110 If-None-Match 弱比较：支持通配符 *、强/弱实体标签及逗号分隔多标签 */
	static boolean etagMatches(String ifNoneMatch, String digest) {
		if (ifNoneMatch == null || ifNoneMatch.isBlank() || digest == null || digest.isBlank()) {
			return false;
		}
		String expected = "\"" + digest + "\"";
		for (String part : ifNoneMatch.split(",")) {
			String token = part.trim();
			if ("*".equals(token)) {
				return true;
			}
			if (token.startsWith("W/") || token.startsWith("w/")) {
				token = token.substring(2).trim();
			}
			if (expected.equals(token)) {
				return true;
			}
		}
		return false;
	}

	private byte[] render(GisLayer layer, int z, int x, int y) {
		byte[] pbf = support.jdbc().queryForObject(SQL, byte[].class,
			z, x, y,
			GisConstants.MVT_EXTENT, GisConstants.MVT_BUFFER,
			layer.getId(),
			GisConstants.MVT_EXTENT, GisConstants.MVT_BUFFER,
			layer.getId(),
			GisConstants.MVT_LAYER_NAME, GisConstants.MVT_EXTENT);
		return pbf == null ? new byte[0] : pbf;
	}
}
