package com.mugsun.boot.security.xss;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.mugsun.boot.common.web.DirectResponse;
import com.mugsun.boot.security.CachedBodyRequestWrapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.UrlPathHelper;

import java.io.IOException;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;

/**
 * 全局入站 XSS 防护过滤器：紧随 {@code RequestBodyCacheFilter}(-100) 执行。
 * <ul>
 *   <li>默认关闭（{@code mugsun.security.xss.enabled=false}），保持纯文本原样落库；</li>
 *   <li>开启后同时覆盖 Query/Form 参数与 JSON 请求体字符串，不污染全局 {@link ObjectMapper}；</li>
 *   <li>支持 {@link XssIgnore} 注解（类或方法级）和 {@code skip-paths} 路径豁免；</li>
 *   <li>{@link XssMode#REJECT} 命中恶意负载时直接返回 HTTP 400 与国际化提示。</li>
 * </ul>
 */
@Component
@Order(-98)
@EnableConfigurationProperties(XssProperties.class)
public class XssProtectionFilter extends OncePerRequestFilter {

	private static final Logger log = LoggerFactory.getLogger(XssProtectionFilter.class);
	private static final AntPathMatcher PATH_MATCHER = new AntPathMatcher();

	private final XssProperties properties;
	private final ObjectMapper objectMapper;
	private final ObjectProvider<RequestMappingHandlerMapping> handlerMappingProvider;

	public XssProtectionFilter(
			XssProperties properties,
			ObjectMapper objectMapper,
			@Qualifier("requestMappingHandlerMapping") ObjectProvider<RequestMappingHandlerMapping> handlerMappingProvider) {
		this.properties = properties;
		this.objectMapper = objectMapper;
		this.handlerMappingProvider = handlerMappingProvider;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		if (!properties.isEnabled()) {
			chain.doFilter(request, response);
			return;
		}
		String contentType = request.getContentType();
		if (contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("multipart/")) {
			chain.doFilter(request, response);
			return;
		}
		String path = UrlPathHelper.defaultInstance.getLookupPathForRequest(request);
		if (isSkippedPath(path) || isHandlerIgnored(request)) {
			chain.doFilter(request, response);
			return;
		}
		XssMode mode = properties.getMode();
		try {
			byte[] body = processJsonBody(request, contentType, mode);
			XssRequestWrapper wrapper = new XssRequestWrapper(request, mode, body);
			wrapper.validateParameters();
			chain.doFilter(wrapper, response);
		} catch (XssViolationException e) {
			log.warn("拦截到疑似 XSS 入站请求 path={}, field={}", path, e.getFieldName());
			response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
			response.setContentType("application/json;charset=UTF-8");
			response.getWriter().write("{\"code\":400,\"success\":false,\"msg\":\""
				+ DirectResponse.jsonMsg(request, "请求内容包含不安全的脚本或标签，已拦截") + "\",\"data\":null}");
		}
	}

	private byte[] processJsonBody(HttpServletRequest request, String contentType, XssMode mode) throws IOException {
		if (contentType == null || !contentType.toLowerCase(Locale.ROOT).contains("application/json")) {
			return null;
		}
		byte[] raw = readRawBody(request);
		if (raw == null || raw.length == 0) {
			return null;
		}
		JsonNode root;
		try {
			root = objectMapper.readTree(raw);
		} catch (Exception ignored) {
			// 非法 JSON 交给 Spring MVC 自身返回格式错误，不在此吞掉
			return raw;
		}
		if (root == null) {
			return raw;
		}
		boolean[] changed = {false};
		JsonNode processed = transformNode("$", root, mode, changed);
		if (!changed[0]) {
			return raw;
		}
		return objectMapper.writeValueAsBytes(processed);
	}

	private static byte[] readRawBody(HttpServletRequest request) throws IOException {
		if (request instanceof CachedBodyRequestWrapper cached) {
			return cached.cachedBody();
		}
		return request.getInputStream().readAllBytes();
	}

	private JsonNode transformNode(String field, JsonNode node, XssMode mode, boolean[] changed) {
		if (node == null || node.isNull()) {
			return node;
		}
		if (node.isTextual()) {
			String original = node.asText();
			String next = XssCleaner.process(field, original, mode);
			if (!original.equals(next)) {
				changed[0] = true;
				return TextNode.valueOf(next);
			}
			return node;
		}
		if (node.isObject()) {
			ObjectNode obj = (ObjectNode) node;
			Iterator<Map.Entry<String, JsonNode>> it = obj.fields();
			while (it.hasNext()) {
				Map.Entry<String, JsonNode> entry = it.next();
				JsonNode updated = transformNode(entry.getKey(), entry.getValue(), mode, changed);
				if (updated != entry.getValue()) {
					entry.setValue(updated);
				}
			}
			return obj;
		}
		if (node.isArray()) {
			ArrayNode arr = (ArrayNode) node;
			for (int i = 0; i < arr.size(); i++) {
				JsonNode item = arr.get(i);
				JsonNode updated = transformNode(field + "[" + i + "]", item, mode, changed);
				if (updated != item) {
					arr.set(i, updated);
				}
			}
			return arr;
		}
		return node;
	}

	private boolean isSkippedPath(String path) {
		if (path == null) {
			return false;
		}
		for (String pattern : properties.getSkipPaths()) {
			if (pattern != null && !pattern.isBlank() && PATH_MATCHER.match(pattern.trim(), path)) {
				return true;
			}
		}
		return false;
	}

	private boolean isHandlerIgnored(HttpServletRequest request) {
		RequestMappingHandlerMapping mapping = handlerMappingProvider.getIfAvailable();
		if (mapping == null) {
			return false;
		}
		try {
			HandlerExecutionChain chain = mapping.getHandler(request);
			if (chain != null && chain.getHandler() instanceof HandlerMethod method) {
				return method.hasMethodAnnotation(XssIgnore.class)
					|| method.getBeanType().isAnnotationPresent(XssIgnore.class);
			}
		} catch (Exception ignored) {
			// 未匹配路由时走正常防护
		}
		return false;
	}
}
