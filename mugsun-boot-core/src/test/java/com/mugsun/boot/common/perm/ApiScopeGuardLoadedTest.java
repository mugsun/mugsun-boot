package com.mugsun.boot.common.perm;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.tool.exception.ForbiddenException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * 接口权限快照未加载态（架构第 6 项）：启动期系统服务不可达时快照还没成功加载过，
 * 守卫必须拒绝已登录请求而不是当作「没有规则」放行；未登录请求仍放行给后面的鉴权层（401）；
 * 真的加载过哪怕规则为空（loaded=true）则回到原有「无命中即放行」语义。
 * 静态索引状态由本测试用例显式布置并在结束后恢复为空快照，避免污染同 JVM 的其它用例。
 */
class ApiScopeGuardLoadedTest {

	private final ApiScopeGuard guard = new ApiScopeGuard();

	@AfterEach
	void restoreLoadedEmpty() throws Exception {
		// 回到「已加载且无规则」的正常基线，不把未加载态留给其它用例
		ApiScopeIndex.replace(List.of(), Map.of());
	}

	private static void setLoaded(boolean loaded) throws Exception {
		Field f = ApiScopeIndex.class.getDeclaredField("loaded");
		f.setAccessible(true);
		f.setBoolean(null, loaded);
		if (!loaded) {
			Field rules = ApiScopeIndex.class.getDeclaredField("rules");
			rules.setAccessible(true);
			rules.set(null, List.of());
			Field grants = ApiScopeIndex.class.getDeclaredField("grants");
			grants.setAccessible(true);
			grants.set(null, Map.of());
		}
	}

	private MockHttpServletRequest request(String uri) {
		return new MockHttpServletRequest("GET", uri);
	}

	@Test
	void deniesLoggedInRequestWhileSnapshotNotLoaded() throws Exception {
		setLoaded(false);
		try (MockedStatic<StpUtil> stp = mockStatic(StpUtil.class);
			 MockedStatic<TenantContext> tenant = mockStatic(TenantContext.class)) {
			when(StpUtil.isLogin()).thenReturn(true);
			when(TenantContext.isPlatformSuperAdmin()).thenReturn(false);
			assertThatThrownBy(() -> guard.preHandle(request("/system/user/list"), new MockHttpServletResponse(), new Object()))
				.isInstanceOf(ForbiddenException.class)
				.hasMessageContaining("尚未加载完成");
		}
	}

	@Test
	void stillLetsUnauthenticatedRequestsThroughToAuthLayer() throws Exception {
		setLoaded(false);
		try (MockedStatic<StpUtil> stp = mockStatic(StpUtil.class)) {
			when(StpUtil.isLogin()).thenReturn(false);
			assertThat(guard.preHandle(request("/actuator/health"), new MockHttpServletResponse(), new Object())).isTrue();
		}
	}

	@Test
	void loadedEmptySnapshotKeepsOriginalNoMatchPassThrough() throws Exception {
		ApiScopeIndex.replace(List.of(), Map.of());
		try (MockedStatic<StpUtil> stp = mockStatic(StpUtil.class);
			 MockedStatic<TenantContext> tenant = mockStatic(TenantContext.class)) {
			when(StpUtil.isLogin()).thenReturn(true);
			when(TenantContext.isPlatformSuperAdmin()).thenReturn(false);
			assertThat(guard.preHandle(request("/system/user/list"), new MockHttpServletResponse(), new Object())).isTrue();
		}
	}

	@Test
	void loadedSnapshotStillDeniesUngrantedRule() throws Exception {
		ApiScopeIndex.replace(
			List.of(new ApiScopeIndex.Rule(1L, "用户管理", "/system/user")), Map.of());
		try (MockedStatic<StpUtil> stp = mockStatic(StpUtil.class);
			 MockedStatic<TenantContext> tenant = mockStatic(TenantContext.class)) {
			when(StpUtil.isLogin()).thenReturn(true);
			when(TenantContext.isPlatformSuperAdmin()).thenReturn(false);
			when(TenantContext.current()).thenReturn("000000");
			when(StpUtil.getRoleList()).thenReturn(List.of("role1"));
			assertThatThrownBy(() -> guard.preHandle(request("/system/user/list"), new MockHttpServletResponse(), new Object()))
				.isInstanceOf(ForbiddenException.class);
		}
	}
}
