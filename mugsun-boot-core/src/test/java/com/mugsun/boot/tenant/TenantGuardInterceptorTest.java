package com.mugsun.boot.tenant;

import cn.dev33.satoken.session.SaSession;
import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.common.constant.TenantConstants;
import com.mugsun.boot.tenant.spi.TenantLookupPort;
import com.mugsun.boot.tenant.spi.TenantSnapshot;
import com.mugsun.core.lock.template.LockTemplate;
import com.mugsun.core.tool.exception.ForbiddenException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * 租户守卫拦截器回归测试：
 * <ol>
 *   <li>已登录但会话缺失 {@code tenantId}（null/空白）时必须 fail-closed 抛 {@link ForbiddenException}；</li>
 *   <li>补齐的 8 组租户级业务前缀均受 SaaS 套餐强管控，未购对应模块的租户管理员（持通配 {@code *}）一律 403。</li>
 * </ol>
 */
class TenantGuardInterceptorTest {

	private static final List<String> EIGHT_NEWLY_GATED_PATHS = List.of(
		"/system/oauth-client/page",
		"/system/top-menu/list",
		"/system/api-key-log/page",
		"/system/api-log/page",
		"/system/error-log/page",
		"/system/usual-log/page",
		"/system/file/page",
		"/system/customer/page"
	);

	@Test
	@DisplayName("已登录会话缺少 tenantId（null 或空白）时必须 fail-closed 拒绝访问")
	void failsClosedWhenSessionTenantMissingOrBlank() {
		TenantLookupPort lookup = mock(TenantLookupPort.class);
		TenantValidator validator = new TenantValidator(lookup, mock(LockTemplate.class));
		TenantGuardInterceptor interceptor = new TenantGuardInterceptor(validator);

		for (Object badTenant : new Object[]{null, "", "   "}) {
			SaSession session = mock(SaSession.class);
			when(session.get(TenantContext.TENANT_SESSION_KEY)).thenReturn(badTenant);
			try (MockedStatic<StpUtil> stp = mockStatic(StpUtil.class)) {
				stp.when(StpUtil::isLogin).thenReturn(true);
				stp.when(StpUtil::getSession).thenReturn(session);
				stp.when(StpUtil::getRoleList).thenReturn(List.of("admin"));

				MockHttpServletRequest req = new MockHttpServletRequest("GET", "/system/user/page");
				assertThatThrownBy(() -> interceptor.preHandle(req, new MockHttpServletResponse(), new Object()))
					.as("sessionTenant=%s 必须 fail-closed 拒绝", badTenant)
					.isInstanceOf(ForbiddenException.class)
					.hasMessageContaining("缺少租户上下文");
			}
		}
	}

	@Test
	@DisplayName("8 组补齐的租户级前缀在受限套餐下被拦截，开通对应路由后放行")
	void eightNewlyGatedPrefixesAreEnforcedByTenantPackage() {
		TenantLookupPort lookup = mock(TenantLookupPort.class);
		when(lookup.findByCode("100001"))
			.thenReturn(new TenantSnapshot("100001", "T1", 1, null, 501L, 10, 0, null));
		when(lookup.findPackageMenuKeys(501L)).thenReturn(Set.of("User"));

		TenantValidator validator = new TenantValidator(lookup, mock(LockTemplate.class));
		TenantGuardInterceptor interceptor = new TenantGuardInterceptor(validator);

		SaSession session = mock(SaSession.class);
		when(session.get(TenantContext.TENANT_SESSION_KEY)).thenReturn("100001");
		try (MockedStatic<StpUtil> stp = mockStatic(StpUtil.class)) {
			stp.when(StpUtil::isLogin).thenReturn(true);
			stp.when(StpUtil::getSession).thenReturn(session);
			stp.when(StpUtil::getRoleList).thenReturn(List.of("admin"));

			// 套餐只含 User → 8 组业务前缀全部 403
			for (String path : EIGHT_NEWLY_GATED_PATHS) {
				MockHttpServletRequest req = new MockHttpServletRequest("GET", path);
				assertThatThrownBy(() -> interceptor.preHandle(req, new MockHttpServletResponse(), new Object()))
					.as("受限套餐访问 %s 必须拒绝", path)
					.isInstanceOf(ForbiddenException.class)
					.hasMessageContaining("不在您的套餐内");
			}

			// 升级套餐包含全部 8 组对应路由 → 全部放行
			when(lookup.findPackageMenuKeys(501L)).thenReturn(Set.of(
				"User", "OauthClient", "TopMenu", "ApiKey", "ApiLog", "ErrorLog", "UsualLog", "Attach", "Customer"));
			validator.evictPackage(501L);
			for (String path : EIGHT_NEWLY_GATED_PATHS) {
				MockHttpServletRequest req = new MockHttpServletRequest("GET", path);
				assertThat(interceptor.preHandle(req, new MockHttpServletResponse(), new Object()))
					.as("授权套餐访问 %s 应放行", path)
					.isTrue();
			}
		}
	}

	@Test
	@DisplayName("平台租户 000000 豁免套餐限制，但非超管仍被平台专属路径拒绝")
	void platformTenantExemptFromPackageButNonAdminStillBlockedOnPlatformOnly() {
		TenantValidator validator = new TenantValidator(mock(TenantLookupPort.class), mock(LockTemplate.class));
		TenantGuardInterceptor interceptor = new TenantGuardInterceptor(validator);

		SaSession session = mock(SaSession.class);
		when(session.get(TenantContext.TENANT_SESSION_KEY)).thenReturn(TenantConstants.DEFAULT_TENANT_ID);
		try (MockedStatic<StpUtil> stp = mockStatic(StpUtil.class)) {
			stp.when(StpUtil::isLogin).thenReturn(true);
			stp.when(StpUtil::getSession).thenReturn(session);
			stp.when(StpUtil::getRoleList).thenReturn(List.of("user"));

			assertThat(interceptor.preHandle(
				new MockHttpServletRequest("GET", "/system/customer/page"),
				new MockHttpServletResponse(), new Object())).isTrue();

			assertThatThrownBy(() -> interceptor.preHandle(
				new MockHttpServletRequest("GET", "/system/tenant/page"),
				new MockHttpServletResponse(), new Object()))
				.isInstanceOf(ForbiddenException.class);
		}
	}
}
