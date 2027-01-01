package com.mugsun.boot.system.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.mugsun.boot.common.constant.FieldMaskConstants;
import com.mugsun.boot.common.crypto.SearchableField;
import com.mugsun.boot.common.crypto.Sm4GcmTypeHandler;
import com.mugsun.boot.common.mask.MaskField;
import com.mugsun.boot.log.AuditField;
import com.mugsun.boot.log.DataRecord;
import com.mugsun.core.mybatis.base.BaseEntity;
import com.mugsun.core.web.jackson.MugsunView;
import com.mugsun.core.web.jackson.Views;
import com.mybatisflex.annotation.Column;
import com.mybatisflex.annotation.Table;

import java.time.LocalDate;

/**
 * 系统用户
 */
@DataRecord(module = "用户管理")
@Table("sys_user")
public class SysUser extends BaseEntity {

	private String username;
	/** 登录口令哈希/入站明文（仅允许反序列化写入，禁止序列化外泄） */
	@JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
	private String password;
	@AuditField("昵称")
	private String nickname;
	/** 真实姓名（档案/主管选择展示） */
	@AuditField("真实姓名")
	private String realName;
	/** 性别：0 未知 / 1 男 / 2 女（字典 user_sex） */
	@AuditField(value = "性别", dict = "user_sex")
	private Integer sex;
	/** 生日 */
	private LocalDate birthday;
	/** 头像 URL（列自 V61；个人中心亦可直写） */
	private String avatar;
	/** 工号/用户编号 */
	@AuditField("工号")
	private String code;
	/** 直属主管用户 id */
	private Long leaderId;
	/** 是否主管：1 是 / 0 否（供 leader-list / 流程选人） */
	private Integer isLeader;
	@AuditField(value = "状态", dict = "user_status")
	private Integer status;
	private Long deptId;
	private Long postId;
	private String tenantId;
	/** 邮箱：通知邮件渠道联系方式 */
	@AuditField("邮箱")
	@MaskField(type = FieldMaskConstants.TYPE_USER_EMAIL)
	private String email;

	@JsonIgnore
	@Column(onInsertValue = "1", onUpdateValue = "session_epoch")
	private Long sessionEpoch;

	public Long getSessionEpoch() {
		return sessionEpoch;
	}

	public void setSessionEpoch(Long sessionEpoch) {
		this.sessionEpoch = sessionEpoch;
	}
	/** 手机号：按角色决策 明文/脱敏/不可见，并同步维护 HMAC-SM3 盲索引以支持密文/精准检索 */
	@AuditField("手机号")
	@SearchableField(exact = true, ngram = 3, hashColumn = "phone_hash", bidxColumn = "phone_bidx")
	@MaskField(type = FieldMaskConstants.TYPE_USER_PHONE)
	private String phone;
	/** 身份证号：SM4-GCM 认证加密存储（零 ECB）+ HMAC-SM3 盲索引检索 + 按角色脱敏 */
	@AuditField("身份证")
	@SearchableField(exact = true, ngram = 3, hashColumn = "id_card_hash", bidxColumn = "id_card_bidx")
	@Column(typeHandler = Sm4GcmTypeHandler.class)
	@MaskField(type = FieldMaskConstants.TYPE_USER_ID_CARD)
	private String idCard;
	/** 身份证精确盲索引（HMAC-SM3，禁止外泄至 API 响应） */
	@JsonIgnore
	private String idCardHash;
	/** 身份证 3-gram 模糊盲索引（HMAC-SM3，禁止外泄至 API 响应） */
	@JsonIgnore
	private String idCardBidx;
	/** 手机号精确盲索引（HMAC-SM3，禁止外泄至 API 响应） */
	@JsonIgnore
	private String phoneHash;
	/** 手机号 3-gram 模糊盲索引（HMAC-SM3，禁止外泄至 API 响应） */
	@JsonIgnore
	private String phoneBidx;

	/** 首次登录须改密：1 是 / 0 否（发放一次性口令时置 1，用户改密后清 0）。
	 * 默认 null：编辑提交未传时保持 null，Flex update 忽略该列，避免被写成 0 清掉强制改密标记。
	 * 新建路径必须显式 set 0/1，禁止 insert null。 */
	private Integer mustChangePassword;

	/** 部门名（展示用，非表列，page/detail 富化填充） */
	@Column(ignore = true)
	private String deptName;
	/** 岗位名（展示用，非表列） */
	@Column(ignore = true)
	private String postName;
	/** 角色名串（展示用，非表列，顿号分隔） */
	@Column(ignore = true)
	private String roleNames;
	/** 直属主管展示名（非表列，page 富化） */
	@Column(ignore = true)
	private String leaderName;
	/** 角色 id 集合（建档/编辑挂角色入参 + detail 回显，非表列；仅详情视图输出） */
	@Column(ignore = true)
	@MugsunView(Views.Detail.class)
	private java.util.List<Long> roleIds;

	public String getUsername() {
		return username;
	}

	public void setUsername(String username) {
		this.username = username;
	}

	public String getPassword() {
		return password;
	}

	public void setPassword(String password) {
		this.password = password;
	}

	public String getNickname() {
		return nickname;
	}

	public void setNickname(String nickname) {
		this.nickname = nickname;
	}

	public String getRealName() {
		return realName;
	}

	public void setRealName(String realName) {
		this.realName = realName;
	}

	public Integer getSex() {
		return sex;
	}

	public void setSex(Integer sex) {
		this.sex = sex;
	}

	public LocalDate getBirthday() {
		return birthday;
	}

	public void setBirthday(LocalDate birthday) {
		this.birthday = birthday;
	}

	public String getAvatar() {
		return avatar;
	}

	public void setAvatar(String avatar) {
		this.avatar = avatar;
	}

	public String getCode() {
		return code;
	}

	public void setCode(String code) {
		this.code = code;
	}

	public Long getLeaderId() {
		return leaderId;
	}

	public void setLeaderId(Long leaderId) {
		this.leaderId = leaderId;
	}

	public Integer getIsLeader() {
		return isLeader;
	}

	public void setIsLeader(Integer isLeader) {
		this.isLeader = isLeader;
	}

	public Integer getStatus() {
		return status;
	}

	public void setStatus(Integer status) {
		this.status = status;
	}

	public Long getDeptId() {
		return deptId;
	}

	public void setDeptId(Long deptId) {
		this.deptId = deptId;
	}

	public Long getPostId() {
		return postId;
	}

	public void setPostId(Long postId) {
		this.postId = postId;
	}

	public String getTenantId() {
		return tenantId;
	}

	public void setTenantId(String tenantId) {
		this.tenantId = tenantId;
	}

	public String getEmail() {
		return email;
	}

	public void setEmail(String email) {
		this.email = email;
	}

	public String getPhone() {
		return phone;
	}

	public void setPhone(String phone) {
		this.phone = phone;
	}

	public String getIdCard() {
		return idCard;
	}

	public void setIdCard(String idCard) {
		this.idCard = idCard;
	}

	public String getIdCardHash() {
		return idCardHash;
	}

	public void setIdCardHash(String idCardHash) {
		this.idCardHash = idCardHash;
	}

	public String getIdCardBidx() {
		return idCardBidx;
	}

	public void setIdCardBidx(String idCardBidx) {
		this.idCardBidx = idCardBidx;
	}

	public String getPhoneHash() {
		return phoneHash;
	}

	public void setPhoneHash(String phoneHash) {
		this.phoneHash = phoneHash;
	}

	public String getPhoneBidx() {
		return phoneBidx;
	}

	public void setPhoneBidx(String phoneBidx) {
		this.phoneBidx = phoneBidx;
	}

	public Integer getMustChangePassword() {
		return mustChangePassword;
	}

	public void setMustChangePassword(Integer mustChangePassword) {
		this.mustChangePassword = mustChangePassword;
	}

	public String getDeptName() {
		return deptName;
	}

	public void setDeptName(String deptName) {
		this.deptName = deptName;
	}

	public String getPostName() {
		return postName;
	}

	public void setPostName(String postName) {
		this.postName = postName;
	}

	public String getRoleNames() {
		return roleNames;
	}

	public void setRoleNames(String roleNames) {
		this.roleNames = roleNames;
	}

	public String getLeaderName() {
		return leaderName;
	}

	public void setLeaderName(String leaderName) {
		this.leaderName = leaderName;
	}

	public java.util.List<Long> getRoleIds() {
		return roleIds;
	}

	public void setRoleIds(java.util.List<Long> roleIds) {
		this.roleIds = roleIds;
	}
}
