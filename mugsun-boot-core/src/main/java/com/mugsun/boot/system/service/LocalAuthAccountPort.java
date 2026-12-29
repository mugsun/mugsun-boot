package com.mugsun.boot.system.service;

import com.mugsun.boot.auth.spi.AuthAccount;
import com.mugsun.boot.auth.spi.AuthAccountPort;
import com.mugsun.boot.auth.spi.OpenUserSummary;
import com.mugsun.boot.config.BizTables;
import com.mugsun.boot.system.entity.SysRole;
import com.mugsun.boot.system.entity.SysUser;
import com.mugsun.boot.system.entity.SysUserRole;
import com.mugsun.boot.system.mapper.SysRoleMapper;
import com.mugsun.boot.system.mapper.SysUserMapper;
import com.mugsun.boot.system.mapper.SysUserRoleMapper;
import com.mugsun.boot.tenant.TenantContext;
import com.mybatisflex.core.query.QueryWrapper;
import com.mybatisflex.core.row.Db;
import com.mybatisflex.core.row.Row;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 认证账号端口本地实现：直连 sys_user / sys_role / sys_user_role。
 */
@Service
public class LocalAuthAccountPort implements AuthAccountPort {

	private final SysUserMapper userMapper;
	private final SysRoleMapper roleMapper;
	private final SysUserRoleMapper userRoleMapper;
	private LocalPermissionLookupPort permissionCache;

	@org.springframework.beans.factory.annotation.Autowired(required = false)
	void setPermissionCache(LocalPermissionLookupPort permissionCache) {
		this.permissionCache = permissionCache;
	}

	public LocalAuthAccountPort(SysUserMapper userMapper, SysRoleMapper roleMapper,
								SysUserRoleMapper userRoleMapper) {
		this.userMapper = userMapper;
		this.roleMapper = roleMapper;
		this.userRoleMapper = userRoleMapper;
	}

	@Override
	public AuthAccount findByTenantAndUsername(String tenantId, String username) {
		if (tenantId == null || username == null) {
			return null;
		}
		SysUser user = TenantContext.ignore(() -> userMapper.selectOneByQuery(
			QueryWrapper.create().eq("tenant_id", tenantId).eq("username", username)));
		return toAccount(user);
	}

	@Override
	public AuthAccount findById(Long userId) {
		if (userId == null) {
			return null;
		}
		SysUser user = TenantContext.ignore(() -> userMapper.selectOneById(userId));
		return toAccount(user);
	}

	@Override
	public AuthAccount findByTenantAndPhone(String tenantId, String phone) {
		if (tenantId == null || tenantId.isBlank() || phone == null || phone.isBlank()) {
			return null;
		}
		SysUser user = TenantContext.ignore(() -> userMapper.selectOneByQuery(
			QueryWrapper.create().eq("tenant_id", tenantId).eq("phone", phone)));
		return toAccount(user);
	}

	@Override
	public AuthAccount findLatestByPhone(String phone) {
		if (phone == null || phone.isBlank()) {
			return null;
		}
		SysUser user = TenantContext.ignore(() -> userMapper.selectOneByQuery(
			QueryWrapper.create().eq("phone", phone).orderBy("id", false)));
		return toAccount(user);
	}

	@Override
	public Map<Long, AuthAccount> findByIdsIgnoreTenant(Collection<Long> userIds) {
		if (userIds == null || userIds.isEmpty()) {
			return Map.of();
		}
		List<SysUser> list = TenantContext.ignore(() ->
			userMapper.selectListByQuery(QueryWrapper.create().in("id", userIds)));
		Map<Long, AuthAccount> map = new HashMap<>(list.size() * 2);
		for (SysUser u : list) {
			map.put(u.getId(), toAccount(u));
		}
		return map;
	}

	@Override
	public boolean existsByTenantAndUsername(String tenantId, String username) {
		if (tenantId == null || username == null) {
			return false;
		}
		long count = TenantContext.ignore(() -> userMapper.selectCountByQuery(
			QueryWrapper.create().eq("tenant_id", tenantId).eq("username", username)));
		return count > 0;
	}

	@Override
	@Transactional(rollbackFor = Exception.class)
	public Long registerUserWithRole(String tenantId, String username, String nickname,
									 String encodedPassword, String phone, String roleCode) {
		return TenantContext.ignore(() -> {
			SysUser user = new SysUser();
			user.setUsername(username);
			user.setNickname(nickname);
			user.setPassword(encodedPassword);
			user.setMustChangePassword(0);
			user.setPhone(phone);
			user.setStatus(1);
			user.setIsLeader(0);
			user.setTenantId(tenantId);
			userMapper.insert(user);
			if (roleCode != null && !roleCode.isBlank()) {
				SysRole role = roleMapper.selectOneByQuery(
					QueryWrapper.create().eq("role_code", roleCode.trim()).eq("tenant_id", tenantId));
				if (role != null) {
					SysUserRole userRole = new SysUserRole();
					userRole.setUserId(user.getId());
					userRole.setRoleId(role.getId());
					userRoleMapper.insert(userRole);
					if (permissionCache != null) {
						permissionCache.evictUser(user.getId());
					}
				}
			}
			return user.getId();
		});
	}

	@Override
	public AuthAccount createSocialUser(String tenantId, String username, String nickname, String encodedPassword) {
		return TenantContext.ignore(() -> {
			SysUser user = new SysUser();
			user.setUsername(username);
			user.setNickname(nickname);
			user.setPassword(encodedPassword);
			user.setMustChangePassword(0);
			user.setStatus(1);
			// is_leader 非空且无业务默认：insert 写显式 NULL 会撞约束整单失败，必须显式给 0（与 registerUserWithRole 同口径）
			user.setIsLeader(0);
			user.setTenantId(tenantId);
			userMapper.insert(user);
			return toAccount(user);
		});
	}

	@Override
	public boolean updateNickname(Long userId, String nickname) {
		if (userId == null) {
			return false;
		}
		return TenantContext.ignore(() -> {
			SysUser user = userMapper.selectOneById(userId);
			if (user == null) {
				return false;
			}
			if (nickname != null && !nickname.isBlank()) {
				user.setNickname(nickname);
			}
			userMapper.update(user);
			return true;
		});
	}

	@Override
	public void updatePassword(Long userId, String encodedPassword, int mustChangePassword) {
		if (userId == null) {
			return;
		}
		TenantContext.ignore(() -> {
			SysUser user = userMapper.selectOneById(userId);
			if (user == null) {
				return null;
			}
			user.setPassword(encodedPassword);
			user.setMustChangePassword(mustChangePassword);
			userMapper.update(user);
			return null;
		});
	}

	@Override
	public String findAvatarById(Long userId) {
		if (userId == null) {
			return null;
		}
		Row avatarRow = TenantContext.ignore(() -> Db.selectOneBySql(
			"SELECT avatar FROM " + BizTables.of("sys_user") + " WHERE id = ?", userId));
		return avatarRow == null ? null : avatarRow.getString("avatar");
	}

	@Override
	public List<OpenUserSummary> listOpenUsers(int limit) {
		int bounded = Math.max(1, Math.min(limit, 200));
		return userMapper.selectListByQuery(QueryWrapper.create().select("username", "nickname").limit(bounded))
			.stream()
			.map(u -> new OpenUserSummary(u.getUsername(), u.getNickname()))
			.toList();
	}

	@Override
	public long countOpenUsers() {
		return userMapper.selectCountByQuery(QueryWrapper.create());
	}

	@Override
	public boolean bindPhoneIfEmpty(Long userId, String phone) {
		if (userId == null || phone == null || phone.isBlank()) {
			return false;
		}
		return TenantContext.ignore(() -> Db.updateBySql(
			"UPDATE " + BizTables.of("sys_user")
				+ " SET phone = ?, update_time = ? "
				+ "WHERE id = ? AND is_deleted = 0 AND (phone IS NULL OR phone = '')",
			phone.trim(), java.time.LocalDateTime.now(), userId) > 0);
	}

	@Override
	@Transactional(rollbackFor = Exception.class)
	public boolean cancelAccount(Long userId, String anonymizedUsername, String encodedRandomPassword) {
		if (userId == null || anonymizedUsername == null || anonymizedUsername.isBlank()
			|| encodedRandomPassword == null || encodedRandomPassword.isBlank()) {
			return false;
		}
		return TenantContext.ignore(() -> {
			int updated = Db.updateBySql(
				"UPDATE " + BizTables.of("sys_user")
					+ " SET username = ?, nickname = ?, real_name = NULL, phone = NULL, email = NULL, avatar = NULL, "
					+ "id_card = NULL, birthday = NULL, password = ?, status = 0, is_deleted = 1, update_time = ? "
					+ "WHERE id = ? AND is_deleted = 0",
				anonymizedUsername, "已注销用户", encodedRandomPassword, java.time.LocalDateTime.now(), userId);
			if (updated <= 0) {
				return false;
			}
			Db.deleteBySql("DELETE FROM " + BizTables.of("sys_user_role") + " WHERE user_id = ?", userId);
			return true;
		});
	}

	private static AuthAccount toAccount(SysUser u) {
		if (u == null) {
			return null;
		}
		return new AuthAccount(
			u.getId(), u.getUsername(), u.getNickname(), u.getPassword(),
			u.getPhone(), u.getEmail(), u.getStatus(), u.getTenantId(), u.getMustChangePassword());
	}
}
