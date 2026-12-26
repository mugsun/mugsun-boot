package com.mugsun.boot.auth;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.web.jackson.MugsunRoleSupplier;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Sa-Token 视图角色提供器：把当前会话角色映射给 {@code mugsun-starter-web} 的 {@code @MugsunView} 动态视图解析器。
 * <p>平台超管（平台租户 + {@code admin} 角色）自动附加 {@code super_admin} 标记以命中 {@code Views.SuperAdmin}；
 * 未登录或非 Web 线程安全回退空集合（由 {@code MugsunViewResolver} 退回默认视图）。
 */
@Component
public class SaTokenMugsunRoleSupplier implements MugsunRoleSupplier {

	@Override
	public Collection<String> getRoles() {
		try {
			if (!StpUtil.isLogin()) {
				return List.of();
			}
			List<String> raw = StpUtil.getRoleList();
			Set<String> roles = new LinkedHashSet<>();
			if (raw != null) {
				roles.addAll(raw);
			}
			if (TenantContext.isPlatformSuperAdmin()) {
				roles.add("super_admin");
			}
			return new ArrayList<>(roles);
		} catch (Exception ignored) {
			return List.of();
		}
	}
}
