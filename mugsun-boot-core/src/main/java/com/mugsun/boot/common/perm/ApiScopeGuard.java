package com.mugsun.boot.common.perm;

import cn.dev33.satoken.exception.SaTokenContextException;
import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.tool.exception.ForbiddenException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.util.UrlPathHelper;

/**
 * 接口权限守卫：请求命中已启用规则时，除平台管理员外必须持有被授权的角色。
 */
public class ApiScopeGuard implements HandlerInterceptor {

	@Override
	public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
		boolean loggedIn;
		try {
			loggedIn = StpUtil.isLogin();
		} catch (SaTokenContextException e) {
			return true;
		}
		if (!loggedIn || TenantContext.isPlatformSuperAdmin()) {
			return true;
		}
		if (!ApiScopeIndex.isLoaded()) {
			// 规则快照还没加载成功（启动期系统服务不可达时是空集）：不能当作「无规则」放行，
			// 否则窗口期内任何登录用户都绕过接口权限。明确拒绝并提示稍后重试。
			throw new ForbiddenException(I18n.get("接口权限规则尚未加载完成，请稍后再试"));
		}
		ApiScopeIndex.Rule rule = ApiScopeIndex.match(UrlPathHelper.defaultInstance.getLookupPathForRequest(request));
		if (rule == null) {
			return true;
		}
		if (ApiScopeIndex.allowed(rule.id(), TenantContext.current(), StpUtil.getRoleList())) {
			return true;
		}
		throw new ForbiddenException(I18n.get("没有接口「{0}」的访问权限，请联系管理员在接口权限中把该路径授给当前角色", rule.name()));
	}
}
