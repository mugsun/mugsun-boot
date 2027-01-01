package com.mugsun.boot.auth.spi;

/**
 * 认证域用户账号凭证快照（含密码哈希，仅限认证服务与系统服务间内部签名链路使用）。
 */
public record AuthAccount(
	Long id,
	String username,
	String nickname,
	String password,
	String phone,
	String email,
	Integer status,
	String tenantId,
	Integer mustChangePassword,
	long sessionEpoch
) {
	public AuthAccount(Long id, String username, String nickname, String password, String phone, String email,
					   Integer status, String tenantId, Integer mustChangePassword) {
		this(id, username, nickname, password, phone, email, status, tenantId, mustChangePassword, 1L);
	}
}
