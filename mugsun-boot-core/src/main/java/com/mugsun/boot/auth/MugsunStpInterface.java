package com.mugsun.boot.auth;

import cn.dev33.satoken.stp.StpInterface;
import com.mugsun.boot.security.spi.PermissionLookupPort;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.List;

/**
 * Sa-Token 权限数据源：用户 → 角色 → 菜单权限码。
 * 权限/角色按全局 user_id 解析，**忽略租户上下文**——不受超管切换/异步透传/开放接口令牌租户影响，
 * 保证鉴权始终基于用户真实身份（否则切换租户即丢失本人权限致越权 403）。
 */
@Component
public class MugsunStpInterface implements StpInterface {

	private final PermissionLookupPort permissionLookup;

	public MugsunStpInterface(PermissionLookupPort permissionLookup) {
		this.permissionLookup = permissionLookup;
	}

	@Override
	public List<String> getPermissionList(Object loginId, String loginType) {
		if (loginId == null) {
			return Collections.emptyList();
		}
		List<String> perms = permissionLookup.findPermissions(Long.valueOf(loginId.toString()));
		return perms == null ? Collections.emptyList() : perms;
	}

	@Override
	public List<String> getRoleList(Object loginId, String loginType) {
		if (loginId == null) {
			return Collections.emptyList();
		}
		List<String> roles = permissionLookup.findRoles(Long.valueOf(loginId.toString()));
		return roles == null ? Collections.emptyList() : roles;
	}
}
