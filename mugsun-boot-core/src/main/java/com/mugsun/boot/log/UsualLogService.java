package com.mugsun.boot.log;

import com.mugsun.boot.common.web.ClientIpResolver;
import com.mugsun.boot.log.spi.UsualLogEntry;
import com.mugsun.boot.log.spi.UsualLogSink;
import com.mugsun.boot.tenant.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.regex.Pattern;

/**
 * 写入通用日志。口令、密钥一类字段会被换成「已隐藏」，写失败不影响原业务；底层委托 {@link UsualLogSink} 落库或上报。
 */
@Service
public class UsualLogService {

	private static final Logger log = LoggerFactory.getLogger(UsualLogService.class);
	private static final Pattern SECRET = Pattern.compile(
		"(?i)(password|secret|token|passwd|pwd)\\s*[:=]\\s*\\S+");

	private final UsualLogSink usualLogSink;

	public UsualLogService(UsualLogSink usualLogSink) {
		this.usualLogSink = usualLogSink;
	}

	public void record(String level, String logId, String data, String tenantId) {
		try {
			HttpServletRequest request = currentRequest();
			String tenant = tenantId == null || tenantId.isBlank() ? TenantContext.current() : tenantId;
			usualLogSink.record(new UsualLogEntry(
				tenant,
				level,
				cut(logId, 64),
				cut(mask(data), 1000),
				request == null ? null : cut(request.getRequestURI(), 255),
				request == null ? null : cut(request.getMethod(), 16),
				request == null ? null : cut(ClientIpResolver.clientIp(request), 64),
				request == null ? null : cut(request.getHeader("User-Agent"), 512)
			));
		} catch (Exception ex) {
			log.warn("通用日志没有写入: {}", ex.getClass().getSimpleName());
		}
	}

	private static HttpServletRequest currentRequest() {
		if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs)) {
			return null;
		}
		return attrs.getRequest();
	}

	private static String mask(String data) {
		if (data == null || data.isBlank()) {
			return "未填写日志内容";
		}
		return SECRET.matcher(data).replaceAll("$1=已隐藏");
	}

	private static String cut(String value, int max) {
		if (value == null) {
			return "";
		}
		String text = value.trim();
		return text.length() <= max ? text : text.substring(0, max);
	}
}
