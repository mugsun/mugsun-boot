package com.mugsun.boot.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Spring Framework 7 原生 {@code ApiVersionConfigurer} 集成测试：
 * 验证不传头默认命中 1.0、显式 {@code X-API-Version: 1.0 / 1.1} 精准路由、非法版本拒绝（400）。
 * <p>采用非静态内部类 + lite 配置类，不触发应用上下文组件扫描，遵守 {@code TestComponentScanGuardTest}。
 */
class ApiVersioningConfigTest {

	@RestController
	class VersionedProbeHandler {
		@GetMapping(value = "/probe/version", version = "1.0")
		String v10() {
			return "v1.0";
		}

		@GetMapping(value = "/probe/version", version = "1.1")
		String v11() {
			return "v1.1";
		}

		@GetMapping("/probe/unversioned")
		String legacy() {
			return "legacy";
		}
	}

	@EnableWebMvc
	@Import(ApiVersioningConfig.class)
	static class TestMvcConfig {
		@Bean
		VersionedProbeHandler versionedProbeHandler() {
			return new ApiVersioningConfigTest().new VersionedProbeHandler();
		}
	}

	private MockMvc createMvc() {
		AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext();
		ctx.register(TestMvcConfig.class);
		ctx.setServletContext(new org.springframework.mock.web.MockServletContext());
		ctx.refresh();
		return MockMvcBuilders.webAppContextSetup(ctx).build();
	}

	@Test
	@DisplayName("不传 X-API-Version 兼容既有接口并默认命中 1.0；显式 1.0/1.1 按头协商；未支持版本返回 400")
	void negotiatesApiVersionViaHeaderNonBreaking() throws Exception {
		MockMvc mvc = createMvc();

		// 既有未声明版本接口零破坏
		mvc.perform(get("/probe/unversioned"))
			.andExpect(status().isOk())
			.andExpect(content().string("legacy"));

		// 省略版本头默认命中 1.0
		mvc.perform(get("/probe/version"))
			.andExpect(status().isOk())
			.andExpect(content().string("v1.0"));

		// 显式 1.0
		mvc.perform(get("/probe/version").header(ApiVersioningConfig.VERSION_HEADER, "1.0"))
			.andExpect(status().isOk())
			.andExpect(content().string("v1.0"));

		// 显式 1.1
		mvc.perform(get("/probe/version").header(ApiVersioningConfig.VERSION_HEADER, "1.1"))
			.andExpect(status().isOk())
			.andExpect(content().string("v1.1"));

		// 未支持版本 → 400
		mvc.perform(get("/probe/version").header(ApiVersioningConfig.VERSION_HEADER, "99.0"))
			.andExpect(status().isBadRequest());
	}
}
