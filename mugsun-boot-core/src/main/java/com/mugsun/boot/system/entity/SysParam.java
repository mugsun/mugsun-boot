package com.mugsun.boot.system.entity;

import com.mugsun.boot.log.AuditField;
import com.mugsun.boot.log.DataRecord;
import com.mugsun.core.mybatis.base.BaseEntity;
import com.mybatisflex.annotation.Column;
import com.mybatisflex.annotation.Table;

/**
 * 系统参数
 */
@DataRecord(module = "参数管理")
@Table("sys_param")
public class SysParam extends BaseEntity {

	@AuditField("参数名称")
	private String paramName;
	@AuditField("参数键名")
	private String paramKey;
	@AuditField("参数键值")
	private String paramValue;
	@AuditField("备注")
	private String remark;

	/** 键里含口令或密钥时为 true，列表不回传原值。 */
	@Column(ignore = true)
	private Boolean sensitive;

	public String getParamName() {
		return paramName;
	}

	public void setParamName(String paramName) {
		this.paramName = paramName;
	}

	public String getParamKey() {
		return paramKey;
	}

	public void setParamKey(String paramKey) {
		this.paramKey = paramKey;
	}

	public String getParamValue() {
		return paramValue;
	}

	public void setParamValue(String paramValue) {
		this.paramValue = paramValue;
	}

	public String getRemark() {
		return remark;
	}

	public void setRemark(String remark) {
		this.remark = remark;
	}

	public Boolean getSensitive() {
		return sensitive;
	}

	public void setSensitive(Boolean sensitive) {
		this.sensitive = sensitive;
	}
}
