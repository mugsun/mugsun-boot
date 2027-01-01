package com.mugsun.boot.common.mask;

import cn.dev33.satoken.exception.SaTokenContextException;
import cn.dev33.satoken.stp.StpUtil;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.servlet.AsyncHandlerInterceptor;

/**
 * 字段脱敏拦截器：请求进入时一次性解析当前用户权限码快照，请求结束清理。
 */
public class FieldMaskInterceptor implements AsyncHandlerInterceptor {

	@Override
	public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
		FieldMaskContext.clear();
		// SSE 完成后 ASYNC 回派无 Sa-Token 请求上下文
		if (request.getDispatcherType() == DispatcherType.ASYNC) {
			return true;
		}
		try {
			if (StpUtil.isLogin()) {
				FieldMaskContext.resolve(StpUtil.getPermissionList());
			}
		} catch (SaTokenContextException ignored) {
			// 异步派发等场景无上下文，跳过脱敏快照
		}
		return true;
	}

	@Override
	public void afterConcurrentHandlingStarted(HttpServletRequest request, HttpServletResponse response, Object handler) {
		FieldMaskContext.clear();
	}

	@Override
	public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
		FieldMaskContext.clear();
	}
}
