package com.mugsun.boot.monitor;

import cn.dev33.satoken.stp.StpUtil;
import tools.jackson.databind.ObjectMapper;
import com.mugsun.boot.common.constant.MonitorConstants;
import com.mugsun.boot.common.web.ClientIpResolver;
import com.mugsun.boot.log.OperationLog;
import com.mugsun.boot.log.spi.ApiLogEntry;
import com.mugsun.boot.log.spi.ApiLogSink;
import com.mugsun.boot.security.CachedBodyRequestWrapper;
import com.mugsun.boot.system.service.ParamService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 全局访问日志过滤器（@Order 紧随 RequestBodyCacheFilter 的 -100 之后）：
 * 直接读 {@link CachedBodyRequestWrapper#cachedBody()} 缓存的请求体原文抓 body，
 * 全请求覆盖（含 GET）；标题按「@OperationLog value ＞ Swagger @Operation summary ＞ @Tag name ＞ uri」回退解析；
 * 参数经 {@link ApiParamMask} 结构化递归脱敏 + 截断后交 {@link ApiLogSink} 异步落库或上报。
 */
@Component
@Order(-90)
public class ApiLogFilter extends OncePerRequestFilter {

	private final ApiLogSink apiLogSink;
	private final ParamService paramService;
	private final ObjectMapper objectMapper;
	private final RequestMappingHandlerMapping handlerMapping;

	public ApiLogFilter(ApiLogSink apiLogSink, ParamService paramService,
						ObjectMapper objectMapper,
						@Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping handlerMapping) {
		this.apiLogSink = apiLogSink;
		this.paramService = paramService;
		this.objectMapper = objectMapper;
		this.handlerMapping = handlerMapping;
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
		throws ServletException, IOException {
		if (isExcluded(request.getRequestURI()) || isMultipart(request)
			|| "websocket".equalsIgnoreCase(request.getHeader("Upgrade"))) {
			chain.doFilter(request, response);
			return;
		}
		long start = System.currentTimeMillis();
		HandlerMethod handler = resolveHandler(request);
		int status = HttpServletResponse.SC_OK;
		try {
			chain.doFilter(request, response);
			status = response.getStatus();
		} catch (Exception e) {
			status = HttpServletResponse.SC_INTERNAL_SERVER_ERROR;
			throw e;
		} finally {
			try {
				record(request, handler, status, System.currentTimeMillis() - start);
			} catch (Exception ignore) {
				// 访问日志是尽力而为通道：任何异常绝不反噬请求链路
			}
		}
	}

	private void record(HttpServletRequest request, HandlerMethod handler, int status, long duration) {
		boolean slow = duration >= slowMs();
		if (!slow && "GET".equalsIgnoreCase(request.getMethod()) && !sampled()) {
			return;
		}
		String method = null;
		String title = null;
		if (handler != null) {
			method = handler.getBeanType().getName() + "." + handler.getMethod().getName();
			OperationLog op = handler.getMethodAnnotation(OperationLog.class);
			if (op != null && !op.value().isBlank()) {
				title = op.value();
			} else {
				Operation operation = handler.getMethodAnnotation(Operation.class);
				if (operation != null && !operation.summary().isBlank()) {
					title = operation.summary();
				} else {
					Tag tag = handler.getBeanType().getAnnotation(Tag.class);
					if (tag != null && !tag.name().isBlank()) {
						title = tag.name();
					}
				}
			}
		}
		Object summary = request.getAttribute(MonitorConstants.ERROR_SUMMARY_ATTR);
		String errorMsg = summary == null ? null : truncate(summary.toString(), MonitorConstants.ERROR_MSG_MAX_LEN);
		apiLogSink.saveAsync(new ApiLogEntry(
			MDC.get(MonitorConstants.TRACE_MDC_KEY),
			title == null ? request.getRequestURI() : title,
			method,
			request.getMethod(),
			request.getRequestURI(),
			extractParams(request),
			currentOperator(),
			ClientIpResolver.clientIp(request),
			truncate(request.getHeader("User-Agent"), MonitorConstants.UA_MAX_LEN),
			status,
			duration,
			slow ? 1 : 0,
			errorMsg
		));
	}

	private String extractParams(HttpServletRequest request) {
		if (request instanceof CachedBodyRequestWrapper wrapper) {
			byte[] body = wrapper.cachedBody();
			if (body != null && body.length > 0) {
				return ApiParamMask.maskJson(objectMapper, new String(body, StandardCharsets.UTF_8));
			}
		}
		return ApiParamMask.maskParams(objectMapper, request.getParameterMap());
	}

	private HandlerMethod resolveHandler(HttpServletRequest request) {
		try {
			HandlerExecutionChain chain = handlerMapping.getHandler(request);
			if (chain != null && chain.getHandler() instanceof HandlerMethod hm) {
				return hm;
			}
		} catch (Exception ignore) {
		}
		return null;
	}

	private String currentOperator() {
		try {
			Object loginId = StpUtil.getLoginIdDefaultNull();
			return loginId == null ? null : loginId.toString();
		} catch (Exception ignore) {
			return null;
		}
	}

	private boolean sampled() {
		return ThreadLocalRandom.current().nextInt(100) < sampleRate();
	}

	private int sampleRate() {
		String value = paramService.getValue(MonitorConstants.PARAM_SAMPLE_RATE);
		try {
			int rate = value == null ? MonitorConstants.DEFAULT_SAMPLE_RATE : Integer.parseInt(value.trim());
			return rate < 0 || rate > 100 ? MonitorConstants.DEFAULT_SAMPLE_RATE : rate;
		} catch (NumberFormatException e) {
			return MonitorConstants.DEFAULT_SAMPLE_RATE;
		}
	}

	private long slowMs() {
		String value = paramService.getValue(MonitorConstants.PARAM_SLOW_MS);
		try {
			long ms = value == null ? MonitorConstants.DEFAULT_SLOW_MS : Long.parseLong(value.trim());
			return ms < 1 ? MonitorConstants.DEFAULT_SLOW_MS : ms;
		} catch (NumberFormatException e) {
			return MonitorConstants.DEFAULT_SLOW_MS;
		}
	}

	private boolean isMultipart(HttpServletRequest request) {
		String contentType = request.getContentType();
		return contentType != null && contentType.toLowerCase().startsWith("multipart/");
	}

	private boolean isExcluded(String uri) {
		if (uri == null) {
			return true;
		}
		for (String prefix : MonitorConstants.API_LOG_EXCLUDES) {
			if (uri.startsWith(prefix)) {
				return true;
			}
		}
		return false;
	}

	private String truncate(String s, int max) {
		if (s == null) {
			return null;
		}
		return s.length() > max ? s.substring(0, max) : s;
	}
}
