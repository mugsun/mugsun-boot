package com.mugsun.boot.config;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import com.mugsun.boot.common.logging.MugsunConsoleLogEncoder;
import com.mugsun.boot.support.TestJson;
import com.mugsun.boot.system.entity.SysTenant;
import com.mugsun.boot.system.entity.SysUser;
import com.mugsun.core.web.config.MugsunWebAutoConfiguration;
import com.mugsun.core.web.jackson.MugsunJacksonProperties;
import com.mugsun.core.web.jackson.MugsunViewResolver;
import com.mugsun.core.web.jackson.SerializationPipelineVerifier;
import com.mugsun.core.web.jackson.Views;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Jackson 3 单管道契约 + {@code @MugsunView} 分层视图 + 控制台日志凭证兜底脱敏回归测试。
 */
class MugsunViewAndLoggingTest {

	@TempDir
	Path home;

	@Test
	@DisplayName("SerializationPipelineVerifier 在 Jackson 3 + MugsunWebAutoConfiguration 上下文中通过，且无 Jackson 2 ObjectMapper Bean")
	void serializationPipelineVerifierPassesWithJackson3Only() {
		new WebApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class, MugsunWebAutoConfiguration.class))
			.withPropertyValues(
				"mugsun.home=" + home,
				"spring.http.converters.preferred-json-mapper=jackson")
			.run(ctx -> {
				assertThat(ctx).hasNotFailed();
				assertThat(ctx).hasSingleBean(JsonMapper.class);
				assertThat(ctx).hasSingleBean(SerializationPipelineVerifier.class);
			});
	}

	@Test
	@DisplayName("@MugsunView 视图投影：Summary 隐藏详情/管理字段，Detail/Admin 按继承链逐层放开，雪花 Long 仍转字符串")
	void mugsunViewProjectsUserAndTenantFieldsByViewLevel() {
		JsonMapper mapper = TestJson.prodJsonMapper();

		SysUser user = new SysUser();
		user.setId(117511537009000132L);
		user.setUsername("alice");
		user.setRoleIds(List.of(1001L, 1002L));

		String summaryJson = mapper.writerWithView(Views.Summary.class).writeValueAsString(user);
		assertThat(summaryJson).contains("\"id\":\"117511537009000132\"");
		assertThat(summaryJson).contains("\"username\":\"alice\"");
		assertThat(summaryJson).doesNotContain("roleIds");

		String detailJson = mapper.writerWithView(Views.Detail.class).writeValueAsString(user);
		assertThat(detailJson).contains("\"roleIds\":[1001,1002]");

		SysTenant tenant = new SysTenant();
		tenant.setTenantCode("acme");
		tenant.setCaptchaTypes("SLIDER,JIGSAW");

		String tenantSummary = mapper.writerWithView(Views.Summary.class).writeValueAsString(tenant);
		assertThat(tenantSummary).contains("\"tenantCode\":\"acme\"");
		assertThat(tenantSummary).doesNotContain("captchaTypes");

		String tenantAdmin = mapper.writerWithView(Views.Admin.class).writeValueAsString(tenant);
		assertThat(tenantAdmin).contains("\"captchaTypes\":\"SLIDER,JIGSAW\"");

		String tenantSuper = mapper.writerWithView(Views.SuperAdmin.class).writeValueAsString(tenant);
		assertThat(tenantSuper).contains("\"captchaTypes\":\"SLIDER,JIGSAW\"");
	}

	@Test
	@DisplayName("MugsunViewResolver 按角色优先级解析：普通用户→Summary，admin→Admin，super_admin→SuperAdmin")
	void mugsunViewResolverRespectsRoleHierarchy() {
		MugsunViewResolver resolver = new MugsunViewResolver(new MugsunJacksonProperties.View());
		assertThat(resolver.resolveByRoles(List.of("user"))).isEqualTo(Views.Summary.class);
		assertThat(resolver.resolveByRoles(List.of("user", "admin"))).isEqualTo(Views.Admin.class);
		assertThat(resolver.resolveByRoles(List.of("admin", "super_admin"))).isEqualTo(Views.SuperAdmin.class);
	}

	@Test
	@DisplayName("MugsunConsoleLogEncoder 在 plain 与 ECS JSON 模式下均通过 LogSecrets 脱敏凭证且保持合法 JSON")
	void consoleLogEncoderMasksSecretsInPlainAndJsonModes() {
		LoggerContext ctx = new LoggerContext();
		ctx.setMDCAdapter(new ch.qos.logback.classic.util.LogbackMDCAdapter());
		Logger logger = ctx.getLogger("com.mugsun.boot.security.Probe");
		LoggingEvent event = new LoggingEvent(
			"com.mugsun.boot.security.Probe",
			logger,
			Level.INFO,
			"auth failure Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.sig12345 /ws?token=my-secret-tok-12345 accessToken=nacos-tok-888 password=TopSecretPass99! safe=hello",
			null,
			null);

		MugsunConsoleLogEncoder plain = new MugsunConsoleLogEncoder();
		plain.setContext(ctx);
		plain.setFormat("plain");
		plain.start();
		String plainOut = new String(plain.encode(event), StandardCharsets.UTF_8);
		plain.stop();

		assertThat(plainOut).doesNotContain("eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.sig12345");
		assertThat(plainOut).doesNotContain("my-secret-tok-12345");
		assertThat(plainOut).doesNotContain("nacos-tok-888");
		assertThat(plainOut).doesNotContain("TopSecretPass99!");
		assertThat(plainOut).contains("***").contains("safe=hello");

		MugsunConsoleLogEncoder ecs = new MugsunConsoleLogEncoder();
		ecs.setContext(ctx);
		ecs.setFormat("json");
		ecs.start();
		String jsonOut = new String(ecs.encode(event), StandardCharsets.UTF_8);
		ecs.stop();

		assertThat(jsonOut).doesNotContain("eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.sig12345");
		assertThat(jsonOut).doesNotContain("my-secret-tok-12345");
		assertThat(jsonOut).doesNotContain("nacos-tok-888");
		assertThat(jsonOut).doesNotContain("TopSecretPass99!");
		assertThat(jsonOut).contains("***").contains("safe=hello");

		JsonNode parsed = TestJson.prodJsonMapper().readTree(jsonOut);
		assertThat(parsed.path("log").path("level").asText()).isEqualTo("INFO");
		assertThat(parsed.path("message").asText()).contains("safe=hello").doesNotContain("TopSecretPass99!");
	}
}
