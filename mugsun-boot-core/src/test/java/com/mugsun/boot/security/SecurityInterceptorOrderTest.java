package com.mugsun.boot.security;

import com.mugsun.boot.common.mask.FieldMaskConfig;
import com.mugsun.boot.common.mask.FieldMaskInterceptor;
import com.mugsun.boot.security.spi.PasswordPolicyPort;
import com.mugsun.boot.tenant.TenantGuardConfig;
import com.mugsun.boot.tenant.TenantGuardInterceptor;
import com.mugsun.boot.tenant.TenantValidator;
import org.junit.jupiter.api.Test;
import org.springframework.core.Ordered;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import static org.mockito.Mockito.*;

class SecurityInterceptorOrderTest {

	@Test
	void loginAndPolicyChecksRunBeforeMaskPermissionResolution() {
		assertOrder(new LoginAuthConfig(new MockEnvironment()), LoginAuthInterceptor.class, 3);
		assertOrder(new ForceChangePasswordConfig(mock(PasswordPolicyPort.class)), ForceChangePasswordInterceptor.class, 5);
		assertOrder(new TenantGuardConfig(mock(TenantValidator.class)), TenantGuardInterceptor.class, 10);
		assertOrder(new FieldMaskConfig(), FieldMaskInterceptor.class, 30);
	}

	private static void assertOrder(WebMvcConfigurer config, Class<? extends HandlerInterceptor> type, int offset) {
		var registry = mock(InterceptorRegistry.class);
		var registration = mock(InterceptorRegistration.class, RETURNS_SELF);
		when(registry.addInterceptor(isA(type))).thenReturn(registration);
		config.addInterceptors(registry);
		verify(registration).order(Ordered.HIGHEST_PRECEDENCE + offset);
	}
}
