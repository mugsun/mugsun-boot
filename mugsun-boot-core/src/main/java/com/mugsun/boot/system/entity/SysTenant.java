package com.mugsun.boot.system.entity;

import com.mugsun.boot.log.AuditField;
import com.mugsun.boot.log.DataRecord;
import com.mugsun.core.mybatis.base.BaseEntity;
import com.mugsun.core.web.jackson.MugsunView;
import com.mugsun.core.web.jackson.Views;
import com.mybatisflex.annotation.Table;

import java.time.LocalDateTime;

/**
 * 租户
 */
@DataRecord(module = "租户管理")
@Table("sys_tenant")
public class SysTenant extends BaseEntity {

	@AuditField("租户编号")
	private String tenantCode;
	@AuditField("租户名称")
	private String tenantName;
	@AuditField("联系人")
	private String contactUser;
	@AuditField("联系电话")
	private String contactPhone;
	@AuditField("过期时间")
	private LocalDateTime expireTime;
	/** 所属套餐（NULL 表示不限功能） */
	@AuditField("所属套餐")
	private Long packageId;
	/** 状态：1正常 0停用 */
	@AuditField("状态")
	private Integer status;
	/** 账号数上限（-1 不限制） */
	@AuditField("账号数上限")
	private Integer accountCount;
	/** 登录等场景的行为验证码开关：1/NULL 开、0 关（仅平台超管可改，见 /system/tenant/captcha） */
	private Integer captchaEnabled;
	/** 启用的验证码题型（逗号分隔，如 SLIDER,ROTATE）；NULL/空 = 平台默认 mugsun.captcha.default-types（仅管理视图输出） */
	@MugsunView(Views.Admin.class)
	private String captchaTypes;

	public String getCaptchaTypes() {
		return captchaTypes;
	}

	public void setCaptchaTypes(String captchaTypes) {
		this.captchaTypes = captchaTypes;
	}

	public String getTenantCode() {
		return tenantCode;
	}

	public void setTenantCode(String tenantCode) {
		this.tenantCode = tenantCode;
	}

	public String getTenantName() {
		return tenantName;
	}

	public void setTenantName(String tenantName) {
		this.tenantName = tenantName;
	}

	public String getContactUser() {
		return contactUser;
	}

	public void setContactUser(String contactUser) {
		this.contactUser = contactUser;
	}

	public String getContactPhone() {
		return contactPhone;
	}

	public void setContactPhone(String contactPhone) {
		this.contactPhone = contactPhone;
	}

	public LocalDateTime getExpireTime() {
		return expireTime;
	}

	public void setExpireTime(LocalDateTime expireTime) {
		this.expireTime = expireTime;
	}

	public Long getPackageId() {
		return packageId;
	}

	public void setPackageId(Long packageId) {
		this.packageId = packageId;
	}

	public Integer getStatus() {
		return status;
	}

	public void setStatus(Integer status) {
		this.status = status;
	}

	public Integer getAccountCount() {
		return accountCount;
	}

	public void setAccountCount(Integer accountCount) {
		this.accountCount = accountCount;
	}

	public Integer getCaptchaEnabled() {
		return captchaEnabled;
	}

	public void setCaptchaEnabled(Integer captchaEnabled) {
		this.captchaEnabled = captchaEnabled;
	}
}
