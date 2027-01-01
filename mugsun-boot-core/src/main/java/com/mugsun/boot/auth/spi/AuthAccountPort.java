package com.mugsun.boot.auth.spi;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 认证账号读写端口。
 * <p>单体版由 {@code LocalAuthAccountPort} 直查 sys_user/sys_role/sys_user_role；
 * 微服务版由 auth 服务经内部签名接口调用 system 服务，避免 auth 直连系统用户表。
 */
public interface AuthAccountPort {

	/** 按租户与用户名查账号（忽略租户过滤） */
	AuthAccount findByTenantAndUsername(String tenantId, String username);

	/** 按用户 ID 查账号（忽略租户过滤） */
	AuthAccount findById(Long userId);

	/** 按手机号查最新账号（按 id 倒序取首条，忽略租户过滤）。同一手机号在多个租户都有账号时结果不确定，
	 *  短信登录带了租户时不要用这条，改用 {@link #findByTenantAndPhone} */
	AuthAccount findLatestByPhone(String phone);

	/** 按租户与手机号查账号（忽略租户过滤，条件里自己带 tenant_id）；同租户同手机号应只有一条，取首条 */
	AuthAccount findByTenantAndPhone(String tenantId, String phone);

	/** 按用户 ID 集合批量查账号（忽略租户过滤，供在线会话列表使用） */
	Map<Long, AuthAccount> findByIdsIgnoreTenant(Collection<Long> userIds);

	/** 校验租户下用户名是否已存在（忽略租户过滤） */
	boolean existsByTenantAndUsername(String tenantId, String username);

	/** 自助注册建号并按角色码绑定默认角色（忽略租户过滤），返回新建用户 ID */
	Long registerUserWithRole(String tenantId, String username, String nickname,
							  String encodedPassword, String phone, String roleCode);

	/** 社交登录自动建号（忽略租户过滤），返回新建账号 */
	AuthAccount createSocialUser(String tenantId, String username, String nickname, String encodedPassword);

	/** 更新昵称（忽略租户过滤）；用户不存在返回 false */
	boolean updateNickname(Long userId, String nickname);

	/** 更新密码及强制改密标记（忽略租户过滤） */
	void updatePassword(Long userId, String encodedPassword, int mustChangePassword);

	/** 在当前事务递增版本，提交后通知会话和权限缓存。 */
	void invalidateSessions(Long userId);

	record SessionEpochAdvanced(Long userId, long epoch, boolean cancelled) {
	}

	/** 查用户头像地址（忽略租户过滤） */
	String findAvatarById(Long userId);

	/** 开放接口：查当前租户下前 limit 个用户的用户名与昵称（按当前租户过滤） */
	List<OpenUserSummary> listOpenUsers(int limit);

	/** 开放接口：统计当前租户下用户总数（按当前租户过滤） */
	long countOpenUsers();

	/** 仅在用户当前手机号为空时安全回填手机号（绝不覆盖已有不同手机号，防劫持）；忽略租户过滤 */
	default boolean bindPhoneIfEmpty(Long userId, String phone) {
		return false;
	}

	/**
	 * PIPL 合规自助注销：事务性不可逆匿名化账号（释放原 username / phone 唯一索引，清空 PII，
	 * 替换高熵随机口令，停用并逻辑删除，保留主键 id 维持历史审计外键完整）。
	 * 返回 true 表示已注销，false 表示用户不存在或已注销。
	 */
	default boolean cancelAccount(Long userId, String anonymizedUsername, String encodedRandomPassword) {
		throw new UnsupportedOperationException("当前 AuthAccountPort 实现不支持自助注销账号");
	}
}
