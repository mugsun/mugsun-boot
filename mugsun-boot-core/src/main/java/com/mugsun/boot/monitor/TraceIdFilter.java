package com.mugsun.boot.monitor;

import cn.hutool.core.util.IdUtil;
import com.mugsun.boot.common.constant.MonitorConstants;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 全站链路追踪过滤器（@Order 最前于 RequestBodyCacheFilter 的 -100，全站单一 traceId 源头）：
 * 入口 {@code X-Trace-Id} 只认 32 位十六进制（大小写、带连字符的 UUID 形态先规范成小写无连字符），
 * 其余写法丢弃并生成新号，防日志/MDC 注入、也保证与 {@code traceparent} 里的跟踪号是同一个数；
 * MDC 放入供日志 pattern 输出；响应头回写供前后端排障对照；finally 严格清除防线程复用串号。
 * <p>异步透传由 {@code TenantTaskDecorator} 同源传播 MDC（G68 租户透传不回归）。
 */
@Component
@Order(-200)
public class TraceIdFilter extends OncePerRequestFilter {

	/** 32 位十六进制（大小写不敏感） */
	private static final Pattern HEX32 = Pattern.compile("[0-9a-fA-F]{32}");

	/** 带连字符的 UUID 形态：8-4-4-4-12 位十六进制 */
	private static final Pattern DASHED_UUID = Pattern.compile(
		"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
		throws ServletException, IOException {
		String traceId = normalize(request.getHeader(MonitorConstants.TRACE_HEADER));
		if (traceId == null) {
			traceId = IdUtil.fastSimpleUUID();
		}
		MDC.put(MonitorConstants.TRACE_MDC_KEY, traceId);
		response.setHeader(MonitorConstants.TRACE_HEADER, traceId);
		try {
			chain.doFilter(request, response);
		} finally {
			MDC.remove(MonitorConstants.TRACE_MDC_KEY);
		}
	}

	/** 把客户端编号规范成 32 位小写十六进制；收不成就返回 null（由调用方生成新号） */
	static String normalize(String value) {
		if (value == null) {
			return null;
		}
		if (HEX32.matcher(value).matches()) {
			return value.toLowerCase(Locale.ROOT);
		}
		if (DASHED_UUID.matcher(value).matches()) {
			return value.replace("-", "").toLowerCase(Locale.ROOT);
		}
		return null;
	}
}
