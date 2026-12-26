package com.mugsun.boot.support;

import com.mugsun.core.web.jackson.Jackson3ContractCustomizer;
import com.mugsun.core.web.jackson.SafeNumberModule;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * 生产同构 Jackson 3 测试工厂：直接复用基座 {@link Jackson3ContractCustomizer} 与 {@link SafeNumberModule}
 * （超过 JS 安全整数 ±2^53 的大 Long/BigInteger 转字符串、常规小 Long 保持数字、{@code @MugsunView} 视图支持），
 * 并对齐 Spring Boot 4 默认行为（原生 Java Time ISO-8601、关闭未知字段报错）。
 * <p>认证、会话、WS 票据、OAuth、安全过滤器等核心单测必须使用本工厂，禁止裸 {@code new ObjectMapper()} / {@code JsonMapper.builder()}。
 */
public final class TestJson {

	private TestJson() {
	}

	/** 生产同构 Jackson 3 {@link JsonMapper}（推荐新测试直接调用） */
	public static JsonMapper prodJsonMapper() {
		JsonMapper.Builder builder = JsonMapper.builder()
			.addModule(new SafeNumberModule())
			.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
		new Jackson3ContractCustomizer().customize(builder);
		return builder.build();
	}

	/** 兼容别名：{@link JsonMapper} 继承自 {@link tools.jackson.databind.ObjectMapper} */
	public static JsonMapper prodObjectMapper() {
		return prodJsonMapper();
	}
}
