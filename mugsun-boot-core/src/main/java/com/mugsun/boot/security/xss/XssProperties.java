package com.mugsun.boot.security.xss;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * 全局入站 XSS 防护配置（{@code mugsun.security.xss}）。
 * <p>默认关闭以保持纯文本原样落库（富文本字段已由 {@code RichTextSanitizer} 单独净化）；
 * 安全合规要求服务端统一拦截或清洗入站参数时，将 {@code enabled} 置为 {@code true} 即可生效。
 */
@ConfigurationProperties(prefix = "mugsun.security.xss")
public class XssProperties {

	/** 是否启用全局入站 XSS 防护（默认关闭，不破坏普通文本原样落库约定） */
	private boolean enabled = false;

	/** 防护模式：CLEAN（清理危险脚本）/ ESCAPE（HTML 转义）/ REJECT（直接拒绝并返回 400） */
	private XssMode mode = XssMode.CLEAN;

	/** 跳过防护的路径模式（Ant 风格）。/inner/** 是服务间内部接口：正文先过内部签名校验，过滤器再改写会让验签正文与业务读到的正文不一致，故跳过 */
	private List<String> skipPaths = new ArrayList<>(List.of(
		"/inner/**",
		"/actuator/**",
		"/v3/api-docs/**",
		"/swagger-ui/**",
		"/doc.html",
		"/system/file/**",
		"/track/collect",
		"/track/replay",
		"/system/gis/layer/*/import"
	));

	public boolean isEnabled() {
		return enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	public XssMode getMode() {
		return mode == null ? XssMode.CLEAN : mode;
	}

	public void setMode(XssMode mode) {
		this.mode = mode == null ? XssMode.CLEAN : mode;
	}

	public List<String> getSkipPaths() {
		return skipPaths;
	}

	public void setSkipPaths(List<String> skipPaths) {
		this.skipPaths = skipPaths == null ? new ArrayList<>() : new ArrayList<>(skipPaths);
	}
}
