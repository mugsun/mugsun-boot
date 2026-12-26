package com.mugsun.boot.auth.entity;

import com.mugsun.boot.common.crypto.Sm4GcmTypeHandler;
import com.mugsun.core.mybatis.base.BaseEntity;
import com.mybatisflex.annotation.Column;
import com.mybatisflex.annotation.Table;

import java.time.LocalDateTime;

/**
 * 用户多因子认证绑定（RFC 6238 TOTP）：
 * 密钥经 {@link Sm4GcmTypeHandler} 认证加密落库；一次性恢复码经 Argon2id 哈希后以 JSON 数组存库。
 */
@Table("sys_user_mfa")
public class SysUserMfa extends BaseEntity {

	private Long userId;
	private String tenantId;
	private String mfaType;
	@Column(typeHandler = Sm4GcmTypeHandler.class)
	private String secret;
	private String recoveryCodes;
	private Integer enabled;
	private LocalDateTime verifiedTime;

	public Long getUserId() {
		return userId;
	}

	public void setUserId(Long userId) {
		this.userId = userId;
	}

	public String getTenantId() {
		return tenantId;
	}

	public void setTenantId(String tenantId) {
		this.tenantId = tenantId;
	}

	public String getMfaType() {
		return mfaType;
	}

	public void setMfaType(String mfaType) {
		this.mfaType = mfaType;
	}

	public String getSecret() {
		return secret;
	}

	public void setSecret(String secret) {
		this.secret = secret;
	}

	public String getRecoveryCodes() {
		return recoveryCodes;
	}

	public void setRecoveryCodes(String recoveryCodes) {
		this.recoveryCodes = recoveryCodes;
	}

	public Integer getEnabled() {
		return enabled;
	}

	public void setEnabled(Integer enabled) {
		this.enabled = enabled;
	}

	public LocalDateTime getVerifiedTime() {
		return verifiedTime;
	}

	public void setVerifiedTime(LocalDateTime verifiedTime) {
		this.verifiedTime = verifiedTime;
	}
}
