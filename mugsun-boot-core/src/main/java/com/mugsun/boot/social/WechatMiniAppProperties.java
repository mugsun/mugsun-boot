package com.mugsun.boot.social;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 微信小程序一键登录配置（前缀 {@code mugsun.social.wechat-miniapp}）。
 * <p>采用微信 2025/2026 标准链路：{@code cgi-bin/stable_token} + {@code sns/jscode2session}
 * + {@code wxa/business/getuserphonenumber}（一次性 phoneCode，不使用已废弃的 encryptedData/iv）。
 */
@Component
@ConfigurationProperties(prefix = "mugsun.social.wechat-miniapp")
public class WechatMiniAppProperties {

	/** 是否启用微信小程序一键登录（默认关闭，配好 appId/appSecret 后开启） */
	private boolean enabled = false;

	/** 小程序 AppID */
	private String appId = "";

	/** 小程序 AppSecret（严禁写入日志或返回前端） */
	private String appSecret = "";

	/** 未绑定平台账号时是否自动建号并绑定（默认 true，符合 C 端小程序一键登录体验） */
	private boolean autoRegister = true;

	/** 是否强制要求手机号授权（true 时未传 phoneCode 拒绝登录；默认 false 允许纯微信登录） */
	private boolean requirePhone = false;

	/** 微信开放接口基础地址（测试可覆盖指向本地 Mock Server） */
	private String apiBaseUrl = "https://api.weixin.qq.com";

	/** HTTP 建连超时（毫秒） */
	private int connectTimeoutMs = 5000;

	/** HTTP 读取超时（毫秒） */
	private int readTimeoutMs = 5000;

	/** 单 IP 每分钟最大登录调用次数（防止恶意刷付费的 getuserphonenumber 接口） */
	private int ipRateLimitPerMinute = 30;

	public boolean isEnabled() {
		return enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	public String getAppId() {
		return appId;
	}

	public void setAppId(String appId) {
		this.appId = appId == null ? "" : appId.trim();
	}

	public String getAppSecret() {
		return appSecret;
	}

	public void setAppSecret(String appSecret) {
		this.appSecret = appSecret == null ? "" : appSecret.trim();
	}

	public boolean isAutoRegister() {
		return autoRegister;
	}

	public void setAutoRegister(boolean autoRegister) {
		this.autoRegister = autoRegister;
	}

	public boolean isRequirePhone() {
		return requirePhone;
	}

	public void setRequirePhone(boolean requirePhone) {
		this.requirePhone = requirePhone;
	}

	public String getApiBaseUrl() {
		return apiBaseUrl;
	}

	public void setApiBaseUrl(String apiBaseUrl) {
		this.apiBaseUrl = (apiBaseUrl == null || apiBaseUrl.isBlank())
			? "https://api.weixin.qq.com" : apiBaseUrl.trim();
	}

	public int getConnectTimeoutMs() {
		return connectTimeoutMs;
	}

	public void setConnectTimeoutMs(int connectTimeoutMs) {
		this.connectTimeoutMs = Math.max(500, connectTimeoutMs);
	}

	public int getReadTimeoutMs() {
		return readTimeoutMs;
	}

	public void setReadTimeoutMs(int readTimeoutMs) {
		this.readTimeoutMs = Math.max(500, readTimeoutMs);
	}

	public int getIpRateLimitPerMinute() {
		return ipRateLimitPerMinute;
	}

	public void setIpRateLimitPerMinute(int ipRateLimitPerMinute) {
		this.ipRateLimitPerMinute = Math.max(1, ipRateLimitPerMinute);
	}
}
