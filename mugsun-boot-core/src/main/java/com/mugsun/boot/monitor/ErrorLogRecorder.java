package com.mugsun.boot.monitor;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.common.constant.MonitorConstants;
import com.mugsun.boot.log.spi.ErrorLogEntry;
import com.mugsun.boot.log.spi.ErrorLogSink;
import com.mugsun.core.web.handler.ErrorLogListener;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

import java.io.PrintWriter;
import java.io.StringWriter;

/**
 * 错误日志记录器：core 全局异常兜底发布的监听实现。
 * 在请求线程内同步捕获上下文后交 {@link ErrorLogSink} 异步落库或上报；并向请求属性回填异常摘要供访问日志记录。
 */
@Component
public class ErrorLogRecorder implements ErrorLogListener {

	private static final String APP_PACKAGE = "com.mugsun";

	private final ErrorLogSink errorLogSink;

	public ErrorLogRecorder(ErrorLogSink errorLogSink) {
		this.errorLogSink = errorLogSink;
	}

	@Override
	public void onError(HttpServletRequest request, Throwable error) {
		String msg = truncate(redact(error.getMessage()), MonitorConstants.ERROR_MSG_MAX_LEN);
		StackTraceElement top = findTopFrame(error);
		request.setAttribute(MonitorConstants.ERROR_SUMMARY_ATTR,
			error.getClass().getSimpleName() + ": " + msg);
		errorLogSink.saveAsync(new ErrorLogEntry(
			MDC.get(MonitorConstants.TRACE_MDC_KEY),
			request.getRequestURI(),
			request.getMethod(),
			error.getClass().getName(),
			msg,
			top == null ? null : top.getClassName(),
			top == null ? null : top.getFileName(),
			top == null ? null : top.getMethodName(),
			top == null ? null : top.getLineNumber(),
			truncate(redact(stacktrace(error)), MonitorConstants.STACK_MAX_LEN),
			MonitorConstants.ERROR_STATUS_TODO,
			currentOperator()
		));
	}

	private StackTraceElement findTopFrame(Throwable error) {
		StackTraceElement[] stack = error.getStackTrace();
		if (stack == null || stack.length == 0) {
			return null;
		}
		for (StackTraceElement e : stack) {
			if (e.getClassName().startsWith(APP_PACKAGE)) {
				return e;
			}
		}
		return stack[0];
	}

	private String currentOperator() {
		try {
			Object loginId = StpUtil.getLoginIdDefaultNull();
			return loginId == null ? null : loginId.toString();
		} catch (Exception ignore) {
			return null;
		}
	}

	private String stacktrace(Throwable error) {
		StringWriter sw = new StringWriter();
		error.printStackTrace(new PrintWriter(sw));
		return sw.toString();
	}

	private String redact(String s) {
		if (s == null) {
			return null;
		}
		return s.replaceAll("\\$2[aby]\\$\\d\\$[./A-Za-z0-9]{53}", "[redacted]");
	}

	private String truncate(String s, int max) {
		if (s == null) {
			return null;
		}
		return s.length() > max ? s.substring(0, max) + "...(truncated)" : s;
	}
}
