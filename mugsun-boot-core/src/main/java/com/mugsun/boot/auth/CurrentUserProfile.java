package com.mugsun.boot.auth;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.auth.spi.AuthAccount;
import com.mugsun.boot.auth.spi.AuthAccountPort;
import com.mugsun.boot.common.constant.FieldMaskConstants;
import com.mugsun.boot.common.constant.RoleConstants;
import com.mugsun.boot.common.mask.FieldMaskConfig;
import com.mugsun.boot.common.mask.FieldMaskContext;
import com.mugsun.boot.common.mask.MaskField;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.tool.exception.ServiceException;

import java.util.LinkedHashSet;
import java.util.List;

/** Web 与 App 共用的展示资料。认证账号的凭证和未经字段权限裁决的手机号不得直接下发。 */
public record CurrentUserProfile(long id, String username, String nickname, List<String> roles,
								 List<String> permissions, String avatar,
								 @MaskField(type = FieldMaskConstants.TYPE_USER_PHONE) String phone, String email,
								 String tenantId, String accountTenantId, Integer mustChangePassword) {

	public static CurrentUserProfile load(AuthAccountPort accounts) {
		AuthAccount user = accounts.findById(StpUtil.getLoginIdAsLong());
		if (user == null) {
			StpUtil.logout();
			throw new ServiceException(AuthTokenSessionService.EXPIRED_MESSAGE);
		}
		var roles = new LinkedHashSet<>(StpUtil.getRoleList());
		// 前端菜单角色只按真实身份派生，租户管理员没有平台超管角色。
		if (TenantContext.isPlatformSuperAdmin()) {
			roles.add(RoleConstants.FRONT_SUPER);
			roles.add(RoleConstants.FRONT_ADMIN);
		} else if (roles.contains(RoleConstants.ADMIN)) {
			roles.add(RoleConstants.FRONT_ADMIN);
		}
		List<String> permissions = FieldMaskContext.current();
		if (permissions == null) {
			permissions = StpUtil.getPermissionList();
		}
		String phone = FieldMaskConfig.USER_PHONE.mask(user.phone(), permissions);
		String activeTenant = TenantContext.current();
		return new CurrentUserProfile(user.id(), user.username(), user.nickname(), List.copyOf(roles),
			permissions, accounts.findAvatarById(user.id()), phone, user.email(),
			activeTenant == null ? user.tenantId() : activeTenant, user.tenantId(), user.mustChangePassword());
	}
}
