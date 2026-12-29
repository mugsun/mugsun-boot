package com.mugsun.boot.log;

import cn.dev33.satoken.stp.StpUtil;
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

/**
 * 操作日志切面：在请求线程收集上下文，交由 {@link OperLogSink} 异步落库或上报，避免阻塞主流程。
 */
@Aspect
@Component
public class OperationLogAspect {

	private final OperLogSink logSink;
	private final tools.jackson.databind.ObjectMapper objectMapper;

	public OperationLogAspect(OperLogSink logSink,
							  tools.jackson.databind.ObjectMapper objectMapper) {
		this.logSink = logSink;
		this.objectMapper = objectMapper;
	}

	@Around("within(com.mugsun..*) && @annotation(operationLog)")
	public Object around(ProceedingJoinPoint point, OperationLog operationLog) throws Throwable {
		long start = System.currentTimeMillis();
		String title = operationLog.value();
		String method = point.getSignature().getDeclaringTypeName() + "." + point.getSignature().getName();
		String params = AuditMask.maskAndTruncate(objectMapper, point.getArgs());
		HttpServletRequest req = currentRequest();
		String requestMethod = req == null ? null : req.getMethod();
		String requestUri = req == null ? null : req.getRequestURI();
		String ip = req == null ? null : ClientIpResolver.clientIp(req);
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
				title, method, requestMethod, requestUri, params, operator, ip,
				status, error, System.currentTimeMillis() - start));
		}
	}

	private HttpServletRequest currentRequest() {
		try {
			ServletRequestAttributes attr = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
			return attr == null ? null : attr.getRequest();
		} catch (Exception ignore) {
			return null;
		}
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
