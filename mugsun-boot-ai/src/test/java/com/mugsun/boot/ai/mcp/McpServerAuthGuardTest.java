package com.mugsun.boot.ai.mcp;

import com.mugsun.boot.ai.AiConstants;
import com.mugsun.boot.ai.AiModuleService;
import com.mugsun.boot.ai.entity.AiMcpTool;
import com.mugsun.boot.ai.mapper.AiMcpToolMapper;
import com.mugsun.boot.ai.service.AiMcpBizService;
import com.mugsun.boot.log.spi.OperLogEntry;
import com.mugsun.boot.log.spi.OperLogSink;
import com.mugsun.boot.oauth.spi.OAuthTokenResolvePort;
import com.mugsun.boot.security.spi.ApiKeyVerifyPort;
import com.mugsun.boot.support.TestJson;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.boot.tenant.TenantValidator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 双向 MCP Server（{@code /api/mcp}）安全与协议守卫单测：
 * 验证未认证 401、缺 scope / 跨租户 403、停用或不存在工具 404、限流 429 与启用工具调用 + 审计落盘。
 */
class McpServerAuthGuardTest {

	private AiModuleService aiModuleService;
	private ApiKeyVerifyPort apiKeyVerifyPort;
	private OAuthTokenResolvePort oauthTokenResolvePort;
	private TenantValidator tenantValidator;
	private AiMcpToolMapper mcpToolMapper;
	private AiMcpBizService mcpBizService;
	private OperLogSink operLogSink;
	private ObjectMapper objectMapper;
	private MockMvc mvc;

	@BeforeEach
	void setUp() {
		aiModuleService = mock(AiModuleService.class);
		when(aiModuleService.isEnabled()).thenReturn(true);
		apiKeyVerifyPort = mock(ApiKeyVerifyPort.class);
		oauthTokenResolvePort = mock(OAuthTokenResolvePort.class);
		tenantValidator = mock(TenantValidator.class);
		mcpToolMapper = mock(AiMcpToolMapper.class);
		mcpBizService = mock(AiMcpBizService.class);
		operLogSink = mock(OperLogSink.class);
		objectMapper = TestJson.prodJsonMapper();

		McpAuthFilter filter = new McpAuthFilter(
			aiModuleService, apiKeyVerifyPort, oauthTokenResolvePort, tenantValidator, objectMapper, 5L,
			new com.mugsun.boot.ratelimit.RedisRateLimiter(java.util.Optional.empty(), true));
		McpServerController controller = new McpServerController(
			aiModuleService, mcpToolMapper, mcpBizService, operLogSink, objectMapper);
		mvc = MockMvcBuilders.standaloneSetup(controller).addFilters(filter).build();
	}

	@AfterEach
	void tearDown() {
		TenantContext.clear();
	}

	@Test
	@DisplayName("未携带凭证访问 /api/mcp 返回 401")
	void unauthenticatedReturns401() throws Exception {
		mvc.perform(post("/api/mcp")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"))
			.andExpect(status().isUnauthorized())
			.andExpect(jsonPath("$.error.code").value(-32001));
	}

	@Test
	@DisplayName("无效 API Key 或过期 Bearer 返回 401")
	void invalidCredentialsReturn401() throws Exception {
		when(apiKeyVerifyPort.verify("AK_BAD", "SK_BAD", "/api/mcp"))
			.thenReturn(ApiKeyVerifyPort.VerifyOutcome.unauthorized("Invalid API key"));
		mvc.perform(post("/api/mcp")
				.header("X-API-Key", "AK_BAD")
				.header("X-API-Secret", "SK_BAD")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
			.andExpect(status().isUnauthorized());

		when(oauthTokenResolvePort.resolveToken("bad-token")).thenReturn(null);
		mvc.perform(post("/api/mcp")
				.header("Authorization", "Bearer bad-token")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
			.andExpect(status().isUnauthorized());
	}

	@Test
	@DisplayName("缺少 ai:mcp:invoke 作用域或携带跨租户 X-Tenant-Id 返回 403")
	void missingScopeOrCrossTenantReturns403() throws Exception {
		// 缺 ai:mcp:invoke
		when(oauthTokenResolvePort.resolveToken("tok-noscope"))
			.thenReturn(new OAuthTokenResolvePort.TokenInfo("c1", "t_alpha", Set.of("read")));
		mvc.perform(post("/api/mcp")
				.header("Authorization", "Bearer tok-noscope")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"))
			.andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value(-32003));

		// 跨租户头伪造
		when(oauthTokenResolvePort.resolveToken("tok-alpha"))
			.thenReturn(new OAuthTokenResolvePort.TokenInfo("c1", "t_alpha", Set.of(McpPrincipal.REQUIRED_SCOPE)));
		mvc.perform(post("/api/mcp")
				.header("Authorization", "Bearer tok-alpha")
				.header("X-Tenant-Id", "t_beta")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}"))
			.andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.message").value("Cross-tenant access denied"));
	}

	@Test
	@DisplayName("tools/list 仅暴露本租户已启用工具且不泄露 apiKey/envJson")
	void toolsListExposesOnlyCallerTenantEnabledTools() throws Exception {
		when(apiKeyVerifyPort.verify("AK_OK", "SK_OK", "/api/mcp"))
			.thenReturn(ApiKeyVerifyPort.VerifyOutcome.ok(
				new ApiKeyVerifyPort.VerifiedApiKey("AK_OK", "t_alpha", Set.of("ai:mcp:invoke"), "/api/mcp")));

		AiMcpTool enabled = new AiMcpTool();
		enabled.setId(10L);
		enabled.setTenantId("t_alpha");
		enabled.setName("weather-lookup");
		enabled.setDescription("Query weather");
		enabled.setStatus(AiConstants.STATUS_ENABLE);
		enabled.setApiKey("SUPER_SECRET_KEY");

		AiMcpTool disabled = new AiMcpTool();
		disabled.setId(11L);
		disabled.setTenantId("t_alpha");
		disabled.setName("disabled-tool");
		disabled.setStatus(0);

		AiMcpTool foreign = new AiMcpTool();
		foreign.setId(12L);
		foreign.setTenantId("t_beta");
		foreign.setName("foreign-tool");
		foreign.setStatus(AiConstants.STATUS_ENABLE);

		when(mcpToolMapper.selectListByQuery(any())).thenReturn(List.of(enabled, disabled, foreign));

		String body = mvc.perform(post("/api/mcp")
				.header("X-API-Key", "AK_OK")
				.header("X-API-Secret", "SK_OK")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"jsonrpc\":\"2.0\",\"id\":\"req-1\",\"method\":\"tools/list\"}"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.result.tools.length()").value(1))
			.andExpect(jsonPath("$.result.tools[0].name").value("weather-lookup"))
			.andReturn().getResponse().getContentAsString();

		assertThat(body).doesNotContain("SUPER_SECRET_KEY").doesNotContain("disabled-tool").doesNotContain("foreign-tool");
	}

	@Test
	@DisplayName("tools/call 调用停用或不存在的工具返回 404，调用启用工具返回 200 并写审计链")
	void toolsCallEnforcesEnabledAndAudits() throws Exception {
		when(oauthTokenResolvePort.resolveToken("tok-alpha"))
			.thenReturn(new OAuthTokenResolvePort.TokenInfo("client-mcp", "t_alpha", Set.of("ai:mcp:invoke")));

		// 1) 停用工具 → 404
		AiMcpTool disabled = new AiMcpTool();
		disabled.setId(20L);
		disabled.setTenantId("t_alpha");
		disabled.setName("legacy-tool");
		disabled.setStatus(0);
		when(mcpToolMapper.selectOneByQuery(any())).thenReturn(disabled);

		mvc.perform(post("/api/mcp")
				.header("Authorization", "Bearer tok-alpha")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"tools/call\",\"params\":{\"name\":\"legacy-tool\"}}"))
			.andExpect(status().isNotFound())
			.andExpect(jsonPath("$.error.code").value(-32004));

		// 2) 启用工具 → 200 + OperLogSink 审计
		AiMcpTool enabled = new AiMcpTool();
		enabled.setId(21L);
		enabled.setTenantId("t_alpha");
		enabled.setName("echo-tool");
		enabled.setStatus(AiConstants.STATUS_ENABLE);
		when(mcpToolMapper.selectOneByQuery(any())).thenReturn(enabled);
		when(mcpBizService.invoke(eq(21L), eq("echo-tool"), any()))
			.thenReturn(Map.of("ok", true, "tool", "echo-tool", "transport", "local", "echo", Map.of("q", "hi")));

		mvc.perform(post("/api/mcp")
				.header("Authorization", "Bearer tok-alpha")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"tools/call\",\"params\":{\"name\":\"echo-tool\",\"arguments\":{\"q\":\"hi\"}}}"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.result.isError").value(false))
			.andExpect(jsonPath("$.result.content[0].type").value("text"));

		ArgumentCaptor<OperLogEntry> captor = ArgumentCaptor.forClass(OperLogEntry.class);
		verify(operLogSink, org.mockito.Mockito.atLeast(2)).saveAsync(captor.capture());
		OperLogEntry last = captor.getAllValues().get(captor.getAllValues().size() - 1);
		assertThat(last.requestUri()).isEqualTo("/api/mcp");
		assertThat(last.operator()).isEqualTo("oauth:client-mcp");
		assertThat(last.status()).isEqualTo(1);
	}

	@Test
	void twoReplicasShareTheSameMinuteWindow() throws Exception {
		var redis = mock(org.springframework.data.redis.core.StringRedisTemplate.class);
		var calls = new java.util.concurrent.atomic.AtomicLong();
		when(redis.execute(org.mockito.ArgumentMatchers.<org.springframework.data.redis.core.script.RedisScript<Long>>any(),
			org.mockito.ArgumentMatchers.eq(java.util.List.of("mugsun:rl:minute:mcp:s1:apikey:tok-a"))))
			.thenAnswer(inv -> calls.incrementAndGet());
		when(apiKeyVerifyPort.verify("tok-a", "v1", "/api/mcp"))
			.thenReturn(ApiKeyVerifyPort.VerifyOutcome.ok(
				new ApiKeyVerifyPort.VerifiedApiKey("tok-a", "s1", Set.of("ai:mcp:invoke"), "/api/mcp")));
		var replicas = new McpAuthFilter[2];
		for (int i = 0; i < 2; i++) {
			var limiter = new com.mugsun.boot.ratelimit.RedisRateLimiter(java.util.Optional.of(redis), false);
			replicas[i] = new McpAuthFilter(aiModuleService, apiKeyVerifyPort, oauthTokenResolvePort,
				tenantValidator, objectMapper, 5, limiter);
		}
		for (int i = 0; i < 10; i++) {
			var request = new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/mcp");
			request.addHeader("X-API-Key", "tok-a");
			request.addHeader("X-API-Secret", "v1");
			var response = new org.springframework.mock.web.MockHttpServletResponse();
			replicas[i % 2].doFilter(request, response, new org.springframework.mock.web.MockFilterChain());
			org.assertj.core.api.Assertions.assertThat(response.getStatus()).isEqualTo(i < 5 ? 200 : 429);
			if (i >= 5) {
				org.assertj.core.api.Assertions.assertThat(response.getHeader("Retry-After")).isEqualTo("60");
			}
		}
		org.assertj.core.api.Assertions.assertThat(calls.get()).isEqualTo(10);
	}

	@Test
	@DisplayName("按调用主体限流：超过每分钟配额返回 429 并附 Retry-After")
	void rateLimitReturns429WithRetryAfter() throws Exception {
		when(apiKeyVerifyPort.verify("AK_RL", "SK_RL", "/api/mcp"))
			.thenReturn(ApiKeyVerifyPort.VerifyOutcome.ok(
				new ApiKeyVerifyPort.VerifiedApiKey("AK_RL", "t_alpha", Set.of("ai:mcp:invoke"), "/api/mcp")));

		for (int i = 0; i < 5; i++) {
			mvc.perform(post("/api/mcp")
					.header("X-API-Key", "AK_RL")
					.header("X-API-Secret", "SK_RL")
					.contentType(MediaType.APPLICATION_JSON)
					.content("{\"jsonrpc\":\"2.0\",\"id\":" + i + ",\"method\":\"initialize\"}"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.result.protocolVersion").value(McpServerController.PROTOCOL_VERSION));
		}
		mvc.perform(post("/api/mcp")
				.header("X-API-Key", "AK_RL")
				.header("X-API-Secret", "SK_RL")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"jsonrpc\":\"2.0\",\"id\":99,\"method\":\"ping\"}"))
			.andExpect(status().isTooManyRequests())
			.andExpect(header().exists("Retry-After"))
			.andExpect(jsonPath("$.error.code").value(-32029));

		// 不同调用主体窗口互不干扰
		when(apiKeyVerifyPort.verify("AK_OTHER", "SK_OTHER", "/api/mcp"))
			.thenReturn(ApiKeyVerifyPort.VerifyOutcome.ok(
				new ApiKeyVerifyPort.VerifiedApiKey("AK_OTHER", "t_alpha", Set.of("ai:mcp:invoke"), "/api/mcp")));
		mvc.perform(post("/api/mcp")
				.header("X-API-Key", "AK_OTHER")
				.header("X-API-Secret", "SK_OTHER")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"jsonrpc\":\"2.0\",\"id\":100,\"method\":\"ping\"}"))
			.andExpect(status().isOk());
	}

	@Test
	@DisplayName("API Key 与 OAuth2 双路径均强制校验租户可用性与 SaaS 套餐 AI/MCP 授权")
	void bothApiKeyAndOAuthEnforceTenantValidityAndAiPackageEntitlement() throws Exception {
		com.mugsun.boot.tenant.spi.TenantLookupPort lookup = mock(com.mugsun.boot.tenant.spi.TenantLookupPort.class);
		com.mugsun.boot.tenant.TenantValidator realValidator = new com.mugsun.boot.tenant.TenantValidator(
			lookup, mock(com.mugsun.core.lock.template.LockTemplate.class));
		McpAuthFilter realFilter = new McpAuthFilter(
			aiModuleService, apiKeyVerifyPort, oauthTokenResolvePort, realValidator, objectMapper, 60L,
			new com.mugsun.boot.ratelimit.RedisRateLimiter(java.util.Optional.empty(), true));
		McpServerController controller = new McpServerController(
			aiModuleService, mcpToolMapper, mcpBizService, operLogSink, objectMapper);
		MockMvc realMvc = MockMvcBuilders.standaloneSetup(controller).addFilters(realFilter).build();

		// 1) 停用租户即使持有效 API Key 也必须返回 403
		when(lookup.findByCode("t_disabled")).thenReturn(
			new com.mugsun.boot.tenant.spi.TenantSnapshot("t_disabled", "Disabled", 0, null, null, 10, 0, null));
		when(apiKeyVerifyPort.verify("AK_DIS", "SK_DIS", "/api/mcp"))
			.thenReturn(ApiKeyVerifyPort.VerifyOutcome.ok(
				new ApiKeyVerifyPort.VerifiedApiKey("AK_DIS", "t_disabled", Set.of("ai:mcp:invoke"), "/api/mcp")));
		realMvc.perform(post("/api/mcp")
				.header("X-API-Key", "AK_DIS")
				.header("X-API-Secret", "SK_DIS")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
			.andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value(-32003));

		// 2) 未购 AI 套餐的租户（仅含 User）：API Key 与 OAuth2 两条路径均必须 403
		when(lookup.findByCode("t_no_ai")).thenReturn(
			new com.mugsun.boot.tenant.spi.TenantSnapshot("t_no_ai", "NoAi", 1, null, 701L, 10, 0, null));
		when(lookup.findPackageMenuKeys(701L)).thenReturn(Set.of("User", "Role"));
		when(apiKeyVerifyPort.verify("AK_NOAI", "SK_NOAI", "/api/mcp"))
			.thenReturn(ApiKeyVerifyPort.VerifyOutcome.ok(
				new ApiKeyVerifyPort.VerifiedApiKey("AK_NOAI", "t_no_ai", Set.of("ai:mcp:invoke"), "/api/mcp")));
		when(oauthTokenResolvePort.resolveToken("tok-noai"))
			.thenReturn(new OAuthTokenResolvePort.TokenInfo("c-noai", "t_no_ai", Set.of("ai:mcp:invoke")));

		realMvc.perform(post("/api/mcp")
				.header("X-API-Key", "AK_NOAI")
				.header("X-API-Secret", "SK_NOAI")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}"))
			.andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value(-32003));

		realMvc.perform(post("/api/mcp")
				.header("Authorization", "Bearer tok-noai")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"ping\"}"))
			.andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value(-32003));

		// 3) 开通 AiMcp 套餐后：API Key 与 OAuth2 两条路径均放行 200
		when(lookup.findPackageMenuKeys(701L)).thenReturn(Set.of("User", "AiMcp"));
		realValidator.evictPackage(701L);

		realMvc.perform(post("/api/mcp")
				.header("X-API-Key", "AK_NOAI")
				.header("X-API-Secret", "SK_NOAI")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"ping\"}"))
			.andExpect(status().isOk());

		realMvc.perform(post("/api/mcp")
				.header("Authorization", "Bearer tok-noai")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"ping\"}"))
			.andExpect(status().isOk());
	}
}
