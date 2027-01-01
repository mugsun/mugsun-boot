package com.mugsun.boot.log;

import tools.jackson.databind.ObjectMapper;
import com.mugsun.boot.common.mask.FieldMaskContext;
import com.mugsun.boot.common.web.ClientIpResolver;
import com.mugsun.boot.log.spi.DataAuditEntry;
import com.mugsun.boot.log.spi.DataAuditSink;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 数据变更审计：记下前后镜像，以及这次改动来自哪个请求；底层委托 {@link DataAuditSink} 落库或上报。
 */
@Service
public class AuditService {

	private static final Logger log = LoggerFactory.getLogger(AuditService.class);

	private final DataAuditSink dataAuditSink;
	private final ObjectMapper objectMapper;
	private final AuditDiffService auditDiffService;

	public AuditService(DataAuditSink dataAuditSink, ObjectMapper objectMapper, AuditDiffService auditDiffService) {
		this.dataAuditSink = dataAuditSink;
		this.objectMapper = objectMapper;
		this.auditDiffService = auditDiffService;
	}

	public void record(String bizTable, String bizId, Object before, Object after, String operator) {
		try {
			HttpServletRequest request = currentRequest();
			dataAuditSink.record(new DataAuditEntry(
				bizTable,
				bizId,
				toJson(before),
				toJson(after),
				toJson(auditDiffService.diff(before, after)),
				operator,
				actionOf(before, after),
				request == null ? null : cut(request.getMethod(), 16),
				request == null ? null : cut(request.getRequestURI(), 255),
				request == null ? null : cut(ClientIpResolver.clientIp(request), 64)
			));
		} catch (Exception e) {
			log.warn("数据变更审计落库失败 bizTable={} bizId={}", bizTable, bizId, e);
		}
	}

	private static String actionOf(Object before, Object after) {
		if (before == null && after != null) {
			return "create";
		}
		if (before != null && after == null) {
			return "delete";
		}
		return "update";
	}

	private static HttpServletRequest currentRequest() {
		if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs)) {
			return null;
		}
		return attrs.getRequest();
	}

	private static String cut(String value, int max) {
		if (value == null) {
			return null;
		}
		String text = value.trim();
		return text.length() <= max ? text : text.substring(0, max);
	}

	private String toJson(Object obj) {
		if (obj == null) {
			return null;
		}
		try {
			return FieldMaskContext.maskedRead(() -> objectMapper.writeValueAsString(obj));
		} catch (Exception e) {
			log.warn("审计快照序列化失败，省略该快照", e);
			return null;
		}
	}
}
