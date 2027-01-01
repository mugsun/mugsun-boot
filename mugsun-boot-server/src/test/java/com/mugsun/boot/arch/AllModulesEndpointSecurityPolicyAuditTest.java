package com.mugsun.boot.arch;

import org.junit.jupiter.api.Test;
import org.springframework.util.ClassUtils;

import static org.assertj.core.api.Assertions.assertThat;

/** 使用应用实际装配的全部模块，确保可选控制器也逐方法通过同一个守卫。 */
class AllModulesEndpointSecurityPolicyAuditTest {

	@Test
	void includesEveryInstalledModule() throws Exception {
		var paths = EndpointSecurityPolicyAuditTest.auditControllers();
		assertThat(paths).contains("/auth/info", "/app/auth/me", "/system/user/page");
		for (String module : java.util.List.of("ai", "gis", "track")) {
			String prefix = "/system/" + module + "/";
			if (ClassUtils.getDefaultClassLoader().getResource("com/mugsun/boot/" + module + "/controller") != null) {
				assertThat(paths).anyMatch(path -> path.startsWith(prefix));
			}
		}
	}
}
