package com.mugsun.boot.system.spi;

/**
 * 组织目录只读用户快照，供非 system 模块跨域读取基础资料（不含密码哈希）。
 */
public record UserProfile(
	Long id,
	String username,
	String nickname,
	Long deptId,
	String phone,
	String email,
	Integer status,
	String tenantId,
	Integer mustChangePassword
) {

	/** 展示名：昵称优先，未填或纯空白时回退用户名 */
	public String displayName() {
		return nickname == null || nickname.isBlank() ? username : nickname;
	}
}
