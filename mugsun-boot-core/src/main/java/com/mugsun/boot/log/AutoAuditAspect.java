package com.mugsun.boot.log;

import cn.dev33.satoken.stp.StpUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mugsun.boot.common.web.ClientIpResolver;
import com.mugsun.boot.log.spi.OperLogEntry;
import com.mugsun.boot.log.spi.OperLogSink;
import jakarta.servlet.http.HttpServletRequest;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Set;

/**
 * 写接口自动审计切面：所有 Controller 的写操作（POST/PUT/DELETE）**无需手工注解**自动留痕。
 * <ul><li>已标 {@link OperationLog} 的方法由 {@link OperationLogAspect} 处理，此处排除避免重复；</li>
 * <li>{@code mugsun.oper-log.exclude-paths} 列出的路径（默认埋点上报 /track/collect、/track/replay 与 /csp-report）不留痕；</li>
 * <li>密码类字段自动脱敏、超长参数截断、交由 {@link OperLogSink} 异步落库或上报。</li></ul>
 */
@Aspect
@Component
public class AutoAuditAspect {

	private static final Set<String> WRITE_METHODS = Set.of("POST", "PUT", "DELETE", "PATCH");

	private final OperLogSink logSink;
	private final ObjectMapper objectMapper;
	private final OperLogProperties properties;

	public AutoAuditAspect(OperLogSink logSink, ObjectMapper objectMapper, OperLogProperties properties) {
		this.logSink = logSink;
		this.objectMapper = objectMapper;
		this.properties = properties;
	}

	@Around("execution(* com.mugsun.boot..*Controller.*(..)) "
		+ "&& !@annotation(com.mugsun.boot.log.OperationLog)")
	public Object around(ProceedingJoinPoint point) throws Throwable {
		HttpServletRequest req = currentRequest();
		String httpMethod = req == null ? null : req.getMethod();
		// 仅写操作自动留痕；读操作（GET）不记
		if (httpMethod == null || !WRITE_METHODS.contains(httpMethod.toUpperCase())) {
			return point.proceed();
		}
		if (properties.isExcluded(pathWithinApp(req))) {
			return point.proceed();
		}
		long start = System.currentTimeMillis();
		String method = point.getSignature().getDeclaringTypeName() + "." + point.getSignature().getName();
		String requestUri = req.getRequestURI();
		String ip = ClientIpResolver.clientIp(req);
		String params = AuditMask.maskAndTruncate(objectMapper, point.getArgs());
		String operator = currentOperator();
		int status = 1;
		String error = null;
		try {
			return point.proceed();
		} catch (Throwable e) {
			status = 0;
			error = e.getMessage();
			throw e;
		} finally {
			logSink.saveAsync(new OperLogEntry(
				"自动留痕", method, httpMethod, requestUri, params, operator, ip,
				status, error, System.currentTimeMillis() - start));
		}
	}

	private HttpServletRequest currentRequest() {
		try {
			ServletRequestAttributes attr = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
			return attr == null ? null : attr.getRequest();
		} catch (Exception e) {
			return null;
		}
	}

	private static String pathWithinApp(HttpServletRequest req) {
		String uri = req.getRequestURI();
		String ctx = req.getContextPath();
		return ctx != null && !ctx.isEmpty() && uri != null && uri.startsWith(ctx) ? uri.substring(ctx.length()) : uri;
	}

	private String currentOperator() {
		try {
			Object loginId = StpUtil.getLoginIdDefaultNull();
			return loginId == null ? null : loginId.toString();
		} catch (Exception ignore) {
			return null;
		}
	}
}
