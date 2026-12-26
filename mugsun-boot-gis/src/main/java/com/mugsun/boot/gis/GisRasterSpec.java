package com.mugsun.boot.gis;

import com.mugsun.core.tool.exception.ServiceException;

import java.net.InetAddress;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 栅格服务图层契约：XYZ / WMS。URL 格式对即可叠加，不绑某一家底图。
 */
public final class GisRasterSpec {

	private GisRasterSpec() {
	}

	public static boolean isRaster(String kind) {
		return GisConstants.KIND_XYZ.equals(kind) || GisConstants.KIND_WMS.equals(kind);
	}

	public static Map<String, Object> normalize(String kind, Object payload) {
		Map<String, Object> src = asMap(payload);
		String url = str(src.get("url"));
		if (url.isEmpty() && src.get("type") == null && payload instanceof String s) {
			url = s.trim();
		}
		if (!url.startsWith("http://") && !url.startsWith("https://")) {
			throw new ServiceException(GisConstants.MSG_RASTER_URL);
		}
		assertSafeExternalUrl(url, GisConstants.MSG_RASTER_URL);
		Map<String, Object> out = new LinkedHashMap<>();
		if (GisConstants.KIND_XYZ.equals(kind)) {
			String low = url.toLowerCase(Locale.ROOT);
			if (!low.contains("{z}") || !low.contains("{x}") || !low.contains("{y}")) {
				throw new ServiceException(GisConstants.MSG_RASTER_URL);
			}
			out.put("type", "XYZ");
			out.put("url", url);
			return out;
		}
		String layers = str(src.get("layers"));
		if (layers.isEmpty()) {
			throw new ServiceException(GisConstants.MSG_RASTER_URL);
		}
		out.put("type", "WMS");
		out.put("url", url);
		out.put("layers", layers);
		String format = str(src.get("format"));
		out.put("format", format.isEmpty() ? "image/png" : format);
		return out;
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> asMap(Object payload) {
		if (payload instanceof Map<?, ?> map) {
			Map<String, Object> out = new LinkedHashMap<>();
			map.forEach((k, v) -> out.put(String.valueOf(k), v));
			return out;
		}
		return new LinkedHashMap<>();
	}

	/**
	 * 校验外部栅格 / 3D Tiles 服务地址，拒绝 userinfo、本地回环、私网网段与云元数据地址（防 SSRF 旁路）。
	 */
	static void assertSafeExternalUrl(String url, String errMsg) {
		URI uri;
		try {
			// 替换模板占位符 {z}/{x}/{y}/{s} 以便严格 URI 解析
			String probe = url.replace("{z}", "0").replace("{x}", "0").replace("{y}", "0").replace("{s}", "a");
			uri = URI.create(probe);
		} catch (IllegalArgumentException e) {
			throw new ServiceException(errMsg);
		}
		if (uri.getUserInfo() != null && !uri.getUserInfo().isEmpty()) {
			throw new ServiceException(errMsg);
		}
		String host = uri.getHost();
		if (host == null || host.isBlank()) {
			throw new ServiceException(errMsg);
		}
		String lower = host.toLowerCase(Locale.ROOT);
		if (lower.startsWith("[") && lower.endsWith("]")) {
			lower = lower.substring(1, lower.length() - 1);
		}
		if ("localhost".equals(lower) || lower.endsWith(".localhost") || lower.endsWith(".local")
			|| lower.endsWith(".internal") || "100.100.100.200".equals(lower)
			|| "169.254.169.254".equals(lower) || "0.0.0.0".equals(lower)) {
			throw new ServiceException(errMsg);
		}
		// 禁止纯数字/IPv4/IPv6 内网与回环字面量
		if (lower.matches("[0-9.]+") || lower.contains(":")) {
			try {
				InetAddress addr = InetAddress.getByName(lower);
				if (addr.isAnyLocalAddress() || addr.isLoopbackAddress() || addr.isLinkLocalAddress()
					|| addr.isSiteLocalAddress() || addr.isMulticastAddress()) {
					throw new ServiceException(errMsg);
				}
			} catch (ServiceException e) {
				throw e;
			} catch (Exception e) {
				throw new ServiceException(errMsg);
			}
		}
	}

	private static String str(Object v) {
		return v == null ? "" : String.valueOf(v).trim();
	}
}
