package com.mugsun.boot.security.xss;

/**
 * 入站参数命中危险 XSS 负载（仅 {@link XssMode#REJECT} 模式抛出）。
 */
public class XssViolationException extends RuntimeException {

	private final String fieldName;

	public XssViolationException(String fieldName) {
		super("请求内容包含不安全的脚本或标签，已拦截");
		this.fieldName = fieldName;
	}

	public String getFieldName() {
		return fieldName;
	}
}
