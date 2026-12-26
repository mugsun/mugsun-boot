package com.mugsun.boot.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ApiVersionConfigurer;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Spring Framework 7 原生 API 版本协商配置：通过可选请求头 {@code X-API-Version} 进行非破坏式版本路由。
 * <p>缺省版本为 {@code 1.0} 且 {@code versionRequired=false}，所有不传版本头的既有客户端零改动兼容；
 * 后续新接口可直接通过 {@code @GetMapping(value = "...", version = "1.1")} 平滑演进。
 */
@Configuration
public class ApiVersioningConfig implements WebMvcConfigurer {

	public static final String VERSION_HEADER = "X-API-Version";
	public static final String DEFAULT_VERSION = "1.0";

	@Override
	public void configureApiVersioning(ApiVersionConfigurer configurer) {
		configurer
			.useRequestHeader(VERSION_HEADER)
			.setDefaultVersion(DEFAULT_VERSION)
			.setVersionRequired(false)
			.addSupportedVersions("1.0", "1.1")
			.detectSupportedVersions(true);
	}
}
