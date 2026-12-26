package com.mugsun.boot.system.entity;

import com.mugsun.boot.common.crypto.Sm4TypeHandler;
import com.mugsun.boot.log.AuditField;
import com.mugsun.boot.log.DataRecord;
import com.mugsun.core.mybatis.base.BaseEntity;
import com.mybatisflex.annotation.Column;
import com.mybatisflex.annotation.Table;

/**
 * 对象存储配置：category 固定键（local/minio/rustfs/aliyun/tencent/huawei/qiniu/s3）映射 Java 配置类，禁类名入库；
 * AK/SK 凭据 SM4-GCM 密文落库、查询自动解密；支持显式 region 与 pathStyle（RustFS / 自定义 VPC 域名）。
 */
@DataRecord(module = "对象存储配置")
@Table("sys_oss")
public class SysOss extends BaseEntity {

	@AuditField("存储名称")
	private String name;
	@AuditField("存储标识")
	private String ossCode;
	@AuditField("存储类型")
	private String category;
	@AuditField("端点地址")
	private String endpoint;
	/** 访问密钥：SM4-GCM 密文落库、查询自动解密 */
	@Column(typeHandler = Sm4TypeHandler.class)
	private String accessKey;
	/** 密钥：SM4-GCM 密文落库、查询自动解密；管理端 page/detail 不回传 */
	@Column(typeHandler = Sm4TypeHandler.class)
	private String secretKey;
	@AuditField("存储桶")
	private String bucketName;
	@AuditField("访问域名")
	private String ossDomain;
	@AuditField("本地路径")
	private String storagePath;
	/** 显式区域（如 cn-north-4 / us-east-1）；非空时优先于端点正则推导，适配自定义 VPC 域名 */
	@AuditField("区域")
	private String region;
	/** 路径风格开关：1 强制路径风格（RustFS/MinIO/自定义网关）、0 强制虚拟主机风格、null 沿用厂商默认 */
	@AuditField("路径风格")
	private Integer pathStyle;
	@AuditField("状态")
	private Integer status;
	@AuditField("备注")
	private String remark;

	public String getName() {
		return name;
	}

	public void setName(String name) {
		this.name = name;
	}

	public String getOssCode() {
		return ossCode;
	}

	public void setOssCode(String ossCode) {
		this.ossCode = ossCode;
	}

	public String getCategory() {
		return category;
	}

	public void setCategory(String category) {
		this.category = category;
	}

	public String getEndpoint() {
		return endpoint;
	}

	public void setEndpoint(String endpoint) {
		this.endpoint = endpoint;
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

	public String getBucketName() {
		return bucketName;
	}

	public void setBucketName(String bucketName) {
		this.bucketName = bucketName;
	}

	public String getOssDomain() {
		return ossDomain;
	}

	public void setOssDomain(String ossDomain) {
		this.ossDomain = ossDomain;
	}

	public String getStoragePath() {
		return storagePath;
	}

	public void setStoragePath(String storagePath) {
		this.storagePath = storagePath;
	}

	public String getRegion() {
		return region;
	}

	public void setRegion(String region) {
		this.region = region;
	}

	public Integer getPathStyle() {
		return pathStyle;
	}

	public void setPathStyle(Integer pathStyle) {
		this.pathStyle = pathStyle;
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
