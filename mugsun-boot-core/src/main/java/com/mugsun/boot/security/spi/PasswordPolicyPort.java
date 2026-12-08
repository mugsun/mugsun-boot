package com.mugsun.boot.security.spi;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 密码合规与历史防重扩展点：解耦强制改密拦截器与安全策略服务对用户/密码历史表的直连。
 */
public interface PasswordPolicyPort {

	/** 查询用户是否仍处于首次登录/重置后的须改密状态 */
	boolean isMustChangePassword(Long userId);

	/** 查询用户最近 {@code limit} 次使用过的密码密文（按时间倒序） */
	List<String> findRecentEncodedPasswords(Long userId, int limit);

	/** 记录一条用户新密码密文 */
	void recordPassword(Long userId, String encodedPassword);

	/** 查询用户最近一次改密时间；无记录返回 {@code null} */
	LocalDateTime findLatestPasswordTime(Long userId);
}
