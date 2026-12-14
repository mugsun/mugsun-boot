package com.mugsun.boot.ratelimit.entity;

import com.mugsun.core.mybatis.base.BaseEntity;
import com.mybatisflex.annotation.Table;

/**
 * 动态限流规则（平台级，无 tenant_id）。
 */
@Table("sys_rate_limit")
public class SysRateLimit extends BaseEntity {

	/** 规则名称 */
	private String ruleName;
	/** 规则编码（全局唯一） */
	private String ruleCode;
	/** 路径模式（支持精确路径与 Ant 通配，如 /auth/login、/system/user/**） */
	private String pathPattern;
	/** HTTP 方法（ALL / GET / POST / PUT / DELETE / PATCH） */
	private String httpMethod;
	/** 限流维度（GLOBAL / IP / USER / TENANT） */
	private String limitType;
	/** 时间窗口内允许的最大请求数 */
	private Integer limitCount;
	/** 时间窗口长度（秒） */
	private Integer windowSeconds;
	/** 状态（1 启用 / 0 禁用） */
	private Integer status;
	/** 备注 */
	private String remark;

	public String getRuleName() {
		return ruleName;
	}

	public void setRuleName(String ruleName) {
		this.ruleName = ruleName;
	}

	public String getRuleCode() {
		return ruleCode;
	}

	public void setRuleCode(String ruleCode) {
		this.ruleCode = ruleCode;
	}

	public String getPathPattern() {
		return pathPattern;
	}

	public void setPathPattern(String pathPattern) {
		this.pathPattern = pathPattern;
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

	public Integer getStatus() {
		return status;
	}

	public void setStatus(Integer status) {
		this.status = status;
	}

	public String getRemark() {
		return remark;
	}

	public void setRemark(String remark) {
		this.remark = remark;
	}
}
