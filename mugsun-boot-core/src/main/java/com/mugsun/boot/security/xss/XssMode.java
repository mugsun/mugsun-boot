package com.mugsun.boot.security.xss;

/**
 * 全局 XSS 防护模式。
 */
public enum XssMode {
	/** 清理危险脚本、事件属性和危险协议，保留普通文本字符 */
	CLEAN,
	/** 对全部输入做 HTML 实体转义 */
	ESCAPE,
	/** 检测到恶意脚本特征时直接拒绝（HTTP 400） */
	REJECT
}
