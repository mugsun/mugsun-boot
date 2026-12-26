package com.mugsun.boot.ratelimit.entity;

import com.mugsun.core.mybatis.base.BaseEntity;
import com.mybatisflex.annotation.Table;

/**
 * 动态限流触发日志（平台级，无 tenant_id）。
 */
@Table("sys_rate_limit_log")
public class SysRateLimitLog extends BaseEntity {

	/** 命中的限流规则 ID */
	private Long ruleId;
	/** 命中的规则编码 */
	private String ruleCode;
	/** 命中的规则名称 */
	private String ruleName;
	/** 实际请求路径 */
	private String requestPath;
	/** 实际 HTTP 方法 */
	private String httpMethod;
	/** 限流维度 */
	private String limitType;
	/** 实际限流主体键（IP / 用户ID / 租户ID / global） */
	private String limitKey;
	/** 客户端 IP */
	private String clientIp;
	/** 触发用户 ID（未登录为空） */
	private Long userId;
	/** 触发租户编号（未登录为空） */
	private String tenantId;
	/** 当时规则配额 */
	private Integer limitCount;
	/** 当时时间窗口（秒） */
	private Integer windowSeconds;
	/** User-Agent（截断至 255 字符） */
	private String userAgent;

	public Long getRuleId() {
		return ruleId;
	}

	public void setRuleId(Long ruleId) {
		this.ruleId = ruleId;
	}

	public String getRuleCode() {
		return ruleCode;
	}

	public void setRuleCode(String ruleCode) {
		this.ruleCode = ruleCode;
	}

	public String getRuleName() {
		return ruleName;
	}

	public void setRuleName(String ruleName) {
		this.ruleName = ruleName;
	}

	public String getRequestPath() {
		return requestPath;
	}

	public void setRequestPath(String requestPath) {
		this.requestPath = requestPath;
	}

	public String getHttpMethod() {
		return httpMethod;
	}

	public void setHttpMethod(String httpMethod) {
		this.httpMethod = httpMethod;
	}

	public String getLimitType() {
		return limitType;
	}

	public void setLimitType(String limitType) {
		this.limitType = limitType;
	}

	public String getLimitKey() {
		return limitKey;
	}

	public void setLimitKey(String limitKey) {
		this.limitKey = limitKey;
	}

	public String getClientIp() {
		return clientIp;
	}

	public void setClientIp(String clientIp) {
		this.clientIp = clientIp;
	}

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

	public Integer getLimitCount() {
		return limitCount;
	}

	public void setLimitCount(Integer limitCount) {
		this.limitCount = limitCount;
	}

	public Integer getWindowSeconds() {
		return windowSeconds;
	}

	public void setWindowSeconds(Integer windowSeconds) {
		this.windowSeconds = windowSeconds;
	}

	public String getUserAgent() {
		return userAgent;
	}

	public void setUserAgent(String userAgent) {
		this.userAgent = userAgent;
	}
}
