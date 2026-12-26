package com.mugsun.boot.system.entity;

import com.mugsun.boot.common.crypto.Sm4TypeHandler;
import com.mugsun.core.mybatis.base.BaseEntity;
import com.mybatisflex.annotation.Column;
import com.mybatisflex.annotation.Table;

/**
 * 短信平台配置
 */
@Table("sys_sms")
public class SysSms extends BaseEntity {

	private String name;
	private String smsCode;
	private String category;
	/** 访问密钥：SM4 密文落库、查询自动解密（历史明文读时放行，见 Sm4Util.decrypt） */
	@Column(typeHandler = Sm4TypeHandler.class)
	private String accessKey;
	/** 密钥：SM4 密文落库、查询自动解密；管理端不回传 */
	@Column(typeHandler = Sm4TypeHandler.class)
	private String secretKey;
	private String signature;
	private String templateId;
	/** 华为云通道地址（sms4j HuaweiConfig.url），其它通道不用 */
	private String endpoint;
	/** 华为云发送方号码（sms4j HuaweiConfig.sender），其它通道不用 */
	private String sender;
	/** 模板变量名（sms4j 的 templateName）：七牛、云片、天翼按这个键名把验证码放进模板参数，其它通道不用 */
	private String templateVar;
	private Integer status;
	private String remark;

	public String getName() {
		return name;
	}

	public void setName(String name) {
		this.name = name;
	}

	public String getSmsCode() {
		return smsCode;
	}

	public void setSmsCode(String smsCode) {
		this.smsCode = smsCode;
	}

	public String getCategory() {
		return category;
	}

	public void setCategory(String category) {
		this.category = category;
	}

	public String getAccessKey() {
		return accessKey;
	}

	public void setAccessKey(String accessKey) {
		this.accessKey = accessKey;
	}

	public String getSecretKey() {
		return secretKey;
	}

	public void setSecretKey(String secretKey) {
		this.secretKey = secretKey;
	}

	public String getSignature() {
		return signature;
	}

	public void setSignature(String signature) {
		this.signature = signature;
	}

	public String getTemplateId() {
		return templateId;
	}

	public void setTemplateId(String templateId) {
		this.templateId = templateId;
	}

	public String getEndpoint() {
		return endpoint;
	}

	public void setEndpoint(String endpoint) {
		this.endpoint = endpoint;
	}

	public String getSender() {
		return sender;
	}

	public void setSender(String sender) {
		this.sender = sender;
	}

	public String getTemplateVar() {
		return templateVar;
	}

	public void setTemplateVar(String templateVar) {
		this.templateVar = templateVar;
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
