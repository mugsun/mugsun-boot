package com.mugsun.boot.common.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import tools.jackson.databind.JsonNode;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.boot.tenant.TenantTaskDecorator;
import com.mugsun.boot.support.TestJson;
import io.micrometer.context.ContextRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Boot 4 原生 ECS JSON 结构化日志切换与虚拟线程 ContextSnapshot 透传测试。
 */
class LogbackEcsAndContextPropagationTest {

	private static final String FIXTURE_CORRELATION_UUID = "a5e150c2-94ca-443f-8656-dcec702fcde2";

	@Test
	@DisplayName("MUGSUN_LOG_FORMAT=json 输出合法 ECS JSON 且携带 traceId 与关联标识；plain 输出可读文本")
	void consoleEncoderSwitchesBetweenEcsJsonAndPlain() throws Exception {
		LoggerContext ctx = new LoggerContext();
		ctx.setMDCAdapter(new ch.qos.logback.classic.util.LogbackMDCAdapter());
		Logger logger = ctx.getLogger("com.mugsun.boot.logging.test");

		MugsunConsoleLogEncoder jsonEncoder = new MugsunConsoleLogEncoder();
		jsonEncoder.setContext(ctx);
		jsonEncoder.setFormat("json");
		jsonEncoder.start();

		try {
			LoggingEvent event = new LoggingEvent("fqcn", logger, Level.INFO, "hello structured log", null, null);
			event.setMDCPropertyMap(java.util.Map.of(
				"traceId", "trace-ecs-9988",
				"correlationId", FIXTURE_CORRELATION_UUID));
			String jsonLine = new String(jsonEncoder.encode(event), StandardCharsets.UTF_8).trim();
			JsonNode node = TestJson.prodObjectMapper().readTree(jsonLine);
			assertThat(node.path("message").asText()).isEqualTo("hello structured log");
			assertThat(node.path("@timestamp").asText()).as("ECS JSON=%s", jsonLine).isNotBlank();
			assertThat(node.path("log").path("level").asText()).as("ECS JSON=%s", jsonLine).isEqualTo("INFO");
			assertThat(node.path("ecs").path("version").asText()).as("ECS JSON=%s", jsonLine).isNotBlank();
			assertThat(jsonLine).contains("trace-ecs-9988");
			assertThat(jsonLine).contains(FIXTURE_CORRELATION_UUID);
		} finally {
			jsonEncoder.stop();
		}

		MugsunConsoleLogEncoder plainEncoder = new MugsunConsoleLogEncoder();
		plainEncoder.setContext(ctx);
		plainEncoder.setFormat("plain");
		plainEncoder.start();
		try {
			LoggingEvent event = new LoggingEvent("fqcn", logger, Level.INFO, "hello plain", null, null);
			String plainLine = new String(plainEncoder.encode(event), StandardCharsets.UTF_8);
			assertThat(plainLine).contains("hello plain");
			assertThat(plainLine.trim()).doesNotStartWith("{");
		} finally {
			plainEncoder.stop();
		}
	}

	@Test
	@DisplayName("TenantTaskDecorator 在 JDK 21 虚拟线程间同时透传 TenantContext、MDC 与 Micrometer ContextSnapshot")
	void virtualThreadTaskDecoratorPropagatesTenantMdcAndContextSnapshot() throws Exception {
		ThreadLocal<String> customSpanHolder = new ThreadLocal<>();
		ContextRegistry.getInstance().registerThreadLocalAccessor(
			"mugsun-test-span", customSpanHolder::get, customSpanHolder::set, customSpanHolder::remove);

		TenantTaskDecorator decorator = new TenantTaskDecorator();
		AtomicReference<String> seenTenant = new AtomicReference<>();
		AtomicReference<String> seenTrace = new AtomicReference<>();
		AtomicReference<String> seenSpan = new AtomicReference<>();

		TenantContext.set("tenant-vt-01");
		MDC.put("traceId", "vt-trace-12345");
		customSpanHolder.set("span-abc-999");
		Runnable decorated;
		try {
			decorated = decorator.decorate(() -> {
				seenTenant.set(TenantContext.current());
				seenTrace.set(MDC.get("traceId"));
				seenSpan.set(customSpanHolder.get());
			});
		} finally {
			TenantContext.clear();
			MDC.clear();
			customSpanHolder.remove();
		}

		CompletableFuture<Void> done = new CompletableFuture<>();
		Thread.ofVirtual().start(() -> {
			try {
				decorated.run();
				assertThat(TenantContext.current()).as("finally 清理租户").isNull();
				assertThat(MDC.get("traceId")).as("finally 清理 MDC").isNull();
				assertThat(customSpanHolder.get()).as("finally 清理 ContextSnapshot").isNull();
				done.complete(null);
			} catch (Throwable t) {
				done.completeExceptionally(t);
			}
		});
		done.get();

		assertThat(seenTenant.get()).isEqualTo("tenant-vt-01");
		assertThat(seenTrace.get()).isEqualTo("vt-trace-12345");
		assertThat(seenSpan.get()).isEqualTo("span-abc-999");
	}
}
