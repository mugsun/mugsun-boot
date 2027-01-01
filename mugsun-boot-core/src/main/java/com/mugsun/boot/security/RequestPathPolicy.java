package com.mugsun.boot.security;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

/** 在过滤器和拦截器中使用相同的应用内路径，无法确定的路径不参与放行匹配。 */
public final class RequestPathPolicy {
	private RequestPathPolicy() {
	}

	public static String withinApp(HttpServletRequest request) {
		String uri = request.getRequestURI();
		String ctx = request.getContextPath();
		if (uri == null) {
			return "/";
		}
		if (ctx != null && !ctx.isEmpty() && (uri.equals(ctx) || uri.startsWith(ctx + "/")
			|| uri.startsWith(ctx + ";"))) {
			uri = uri.substring(ctx.length());
		}
		return uri;
	}

	public static String path(HttpServletRequest request) {
		return normalize(withinApp(request));
	}

	public static String normalize(String path) {
		if (path == null || path.isEmpty()) {
			return "/";
		}
		String p = path.replaceAll(";[^/]*", "");
		try {
			for (int i = 0; i < 2 && p.indexOf('%') >= 0; i++) {
				p = URLDecoder.decode(p.replace("+", "%2B"), StandardCharsets.UTF_8);
			}
		} catch (IllegalArgumentException ex) {
			return null;
		}
		if (p.indexOf('\\') >= 0 || p.indexOf('\0') >= 0 || p.indexOf(';') >= 0
			|| p.indexOf('%') >= 0 || p.indexOf('\uFFFD') >= 0) {
			return null;
		}
		StringBuilder out = new StringBuilder(p.length());
		for (String part : p.split("/")) {
			if (".".equals(part) || "..".equals(part)) {
				return null;
			}
			if (!part.isEmpty()) {
				out.append('/').append(part);
			}
		}
		return out.isEmpty() ? "/" : out.toString();
	}
}
