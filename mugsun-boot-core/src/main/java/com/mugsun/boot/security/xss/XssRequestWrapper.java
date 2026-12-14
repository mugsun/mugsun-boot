package com.mugsun.boot.security.xss;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 入站 XSS 防护请求包装：覆盖查询/表单参数与（已处理的）JSON 请求体字节。
 * 请求头不改写，避免损坏认证令牌、代理头或浏览器标准头。
 */
final class XssRequestWrapper extends HttpServletRequestWrapper {

	private final XssMode mode;
	private final byte[] sanitizedBody;
	private Map<String, String[]> sanitizedParams;

	XssRequestWrapper(HttpServletRequest request, XssMode mode, byte[] sanitizedBody) {
		super(request);
		this.mode = mode;
		this.sanitizedBody = sanitizedBody;
	}

	/** 立即校验全部查询/表单参数（REJECT 模式下在进 Controller 前直接拦截） */
	void validateParameters() {
		ensureParameters();
	}

	private Map<String, String[]> ensureParameters() {
		if (sanitizedParams != null) {
			return sanitizedParams;
		}
		Map<String, String[]> raw = super.getParameterMap();
		if (raw == null || raw.isEmpty()) {
			sanitizedParams = Collections.emptyMap();
			return sanitizedParams;
		}
		Map<String, String[]> copy = new LinkedHashMap<>(raw.size());
		for (Map.Entry<String, String[]> entry : raw.entrySet()) {
			String name = entry.getKey();
			String[] values = entry.getValue();
			if (values == null) {
				copy.put(name, null);
				continue;
			}
			String[] cleaned = new String[values.length];
			for (int i = 0; i < values.length; i++) {
				cleaned[i] = XssCleaner.process(name, values[i], mode);
			}
			copy.put(name, cleaned);
		}
		sanitizedParams = Collections.unmodifiableMap(copy);
		return sanitizedParams;
	}

	@Override
	public String getParameter(String name) {
		String[] values = ensureParameters().get(name);
		return values != null && values.length > 0 ? values[0] : null;
	}

	@Override
	public String[] getParameterValues(String name) {
		String[] values = ensureParameters().get(name);
		return values == null ? null : values.clone();
	}

	@Override
	public Map<String, String[]> getParameterMap() {
		return ensureParameters();
	}

	@Override
	public ServletInputStream getInputStream() throws IOException {
		if (sanitizedBody == null) {
			return super.getInputStream();
		}
		ByteArrayInputStream bais = new ByteArrayInputStream(sanitizedBody);
		return new ServletInputStream() {
			@Override
			public int read() {
				return bais.read();
			}

			@Override
			public boolean isFinished() {
				return bais.available() == 0;
			}

			@Override
			public boolean isReady() {
				return true;
			}

			@Override
			public void setReadListener(ReadListener listener) {
			}
		};
	}

	@Override
	public BufferedReader getReader() throws IOException {
		if (sanitizedBody == null) {
			return super.getReader();
		}
		return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
	}

	@Override
	public int getContentLength() {
		return sanitizedBody == null ? super.getContentLength() : sanitizedBody.length;
	}

	@Override
	public long getContentLengthLong() {
		return sanitizedBody == null ? super.getContentLengthLong() : sanitizedBody.length;
	}
}
