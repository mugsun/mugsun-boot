package com.mugsun.boot.gis.engine;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import tools.jackson.databind.JsonNode;
import com.mugsun.boot.gis.GisConstants;
import com.mugsun.core.tool.exception.ServiceException;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletionException;

/**
 * Google Map Tiles session + Geocoding API；WGS84。瓦片 Key 未开地理编码时统一报检索不可用。
 */
@Component
public class GoogleEngine implements GisMapEngine {

	private final GisUpstreamHttp http;
	// 会话按一天有效期提前一分钟刷新，同一密钥摘要和地图类型只发起一次请求。
	private final Cache<String, String> sessions = Caffeine.newBuilder()
		.maximumSize(1_024).expireAfterWrite(Duration.ofDays(1).minusMinutes(1)).build();

	public GoogleEngine(GisUpstreamHttp http) {
		this.http = http;
	}

	@Override
	public String code() {
		return GisConstants.PROVIDER_GOOGLE;
	}

	@Override
	public String tileUri(String layer, int z, int x, int y, String key) throws Exception {
		String mapType = "img".equals(GisGeoHits.normalizeLayer(layer)) ? "satellite" : "roadmap";
		String session = session(key, mapType);
		return "https://tile.googleapis.com/v1/2dtiles/" + z + "/" + x + "/" + y
			+ "?session=" + session + "&key=" + key;
	}

	@Override
	public List<Map<String, Object>> search(String q, Double wgsLon, Double wgsLat, String key) throws Exception {
		String url = "https://maps.googleapis.com/maps/api/geocode/json?address="
			+ URLEncoder.encode(q, StandardCharsets.UTF_8) + "&key=" + key;
		// 审计 57：带地图中心时附 bounds 偏置（中心 ±0.5°），与高德 location 偏置同思路，避免同名地名跳到异国
		String bounds = viewportBounds(wgsLon, wgsLat);
		if (bounds != null) {
			url += "&bounds=" + bounds;
		}
		JsonNode root = get(url);
		assertGeocode(root);
		List<Map<String, Object>> list = new ArrayList<>();
		JsonNode rows = root.path("results");
		if (rows.isArray()) {
			int n = Math.min(rows.size(), 10);
			for (int i = 0; i < n; i++) {
				JsonNode item = rows.get(i);
				double[] wgs = geoLocation(item.path("geometry").path("location"));
				if (wgs == null) {
					continue;
				}
				String name = GisGeoHits.firstNonBlank(GisGeoHits.text(item, "formatted_address"), q);
				list.add(GisGeoHits.poi(name, GisGeoHits.text(item, "formatted_address"), wgs[0], wgs[1], "geocode"));
			}
		}
		return GisGeoHits.cap(list, 12);
	}

	@Override
	public Map<String, Object> reverse(double wgsLon, double wgsLat, String key) throws Exception {
		JsonNode root = get("https://maps.googleapis.com/maps/api/geocode/json?latlng="
			+ GisGeoHits.fmt(wgsLat) + "," + GisGeoHits.fmt(wgsLon) + "&key=" + key);
		assertGeocode(root);
		JsonNode first = root.path("results").path(0);
		String[] parts = googleComponents(first.path("address_components"));
		return GisGeoHits.reverse(wgsLon, wgsLat,
			GisGeoHits.text(first, "formatted_address"),
			parts[0], parts[1], parts[2], parts[3]);
	}

	@Override
	public boolean allowedTileHost(String host) {
		return host != null && host.toLowerCase(Locale.ROOT).endsWith("googleapis.com");
	}

	private String session(String key, String mapType) throws Exception {
		byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
		String cacheKey = HexFormat.of().formatHex(digest) + ":" + mapType;
		try {
			return sessions.get(cacheKey, id -> {
				try {
					return createSession(key, mapType);
				} catch (Exception e) {
					throw new CompletionException(e);
				}
			});
		} catch (CompletionException e) {
			if (e.getCause() instanceof Exception cause) {
				throw cause;
			}
			throw e;
		}
	}

	private String createSession(String key, String mapType) throws Exception {
		String body = "{\"mapType\":\"" + mapType + "\",\"language\":\"zh-CN\",\"region\":\"US\"}";
		JsonNode n = http.postJson(
			URI.create("https://tile.googleapis.com/v1/createSession?key=" + key),
			body, this::allowedTileHost);
		String token = n.path("session").asText(null);
		if (token == null || token.isBlank()) {
			throw new ServiceException("Google 会话创建失败");
		}
		return token;
	}

	private JsonNode get(String url) throws Exception {
		return http.getJson(URI.create(url), this::allowedTileHost);
	}

	private static void assertGeocode(JsonNode root) {
		String status = root.path("status").asText("");
		if ("OK".equals(status) || "ZERO_RESULTS".equals(status)) {
			return;
		}
		throw new ServiceException(GisConstants.MSG_SEARCH_UPSTREAM);
	}

	/** 中心 ±0.5° 的 Geocoding bounds 参数（SW|NE，纬度钳 [-90,90]、经度钳 [-180,180]）；中心缺失返回 null */
	static String viewportBounds(Double lon, Double lat) {
		if (lon == null || lat == null || !Double.isFinite(lon) || !Double.isFinite(lat)) {
			return null;
		}
		double r = 0.5d;
		double swLat = Math.max(-90d, lat - r);
		double neLat = Math.min(90d, lat + r);
		double swLon = Math.max(-180d, lon - r);
		double neLon = Math.min(180d, lon + r);
		return GisGeoHits.fmt(swLat) + "," + GisGeoHits.fmt(swLon) + "|" + GisGeoHits.fmt(neLat) + "," + GisGeoHits.fmt(neLon);
	}

	private static double[] geoLocation(JsonNode loc) {
		if (loc == null || !loc.isObject() || !loc.has("lng") || !loc.has("lat")) {
			return null;
		}
		return new double[] { loc.path("lng").asDouble(), loc.path("lat").asDouble() };
	}

	private static String[] googleComponents(JsonNode comps) {
		String province = "";
		String city = "";
		String county = "";
		String poi = "";
		if (comps.isArray()) {
			for (JsonNode c : comps) {
				String types = c.path("types").toString();
				String name = GisGeoHits.text(c, "long_name");
				if (types.contains("administrative_area_level_1") && province.isBlank()) {
					province = name;
				} else if ((types.contains("\"locality\"") || types.contains("administrative_area_level_2"))
					&& city.isBlank()) {
					city = name;
				} else if ((types.contains("sublocality") || types.contains("administrative_area_level_3"))
					&& county.isBlank()) {
					county = name;
				} else if (types.contains("point_of_interest") && poi.isBlank()) {
					poi = name;
				}
			}
		}
		return new String[] { province, city, county, poi };
	}
}
