package com.mugsun.boot.auth;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * PIPL 合规自助注销配置（前缀 {@code mugsun.auth.account-delete}）。
 */
@Component
@ConfigurationProperties(prefix = "mugsun.auth.account-delete")
public class AccountDeleteProperties {

	/** 是否开放用户自助注销账号（默认 true，满足《个人信息保护法》第 47 条与工信部合规要求） */
	private boolean enabled = true;

	/** 是否强制要求二次身份验证（口令或短信验证码）；默认 false，传了凭证时仍强制校验 */
	private boolean requireVerify = false;

	public boolean isEnabled() {
		return enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	public boolean isRequireVerify() {
		return requireVerify;
	}

	public void setRequireVerify(boolean requireVerify) {
		this.requireVerify = requireVerify;
	}
}
