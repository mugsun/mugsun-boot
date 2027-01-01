package com.mugsun.boot.ai.controller;

import com.mugsun.boot.ai.entity.AiSecret;
import com.mugsun.boot.ai.service.AiSettlementService;
import com.mugsun.boot.ai.service.AiModelBizService;
import com.mugsun.boot.ai.service.AiQuotaBizService;
import com.mugsun.boot.ai.service.AiSecretBizService;
import com.mugsun.boot.ai.support.AiLlmClient;
import com.mugsun.core.tool.exception.ServiceException;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * AiOpenApiController 异常脱敏：保留业务 {@link ServiceException} 文案，非业务异常统一返回友好中文提示。
 */
class AiOpenApiControllerErrorTest {

	@Test
	@DisplayName("非 ServiceException 异常不透传底层 message")
	void sanitizesUnexpectedException() {
		AiSecretBizService secrets = mock(AiSecretBizService.class);
		AiQuotaBizService quotas = mock(AiQuotaBizService.class);
		AiSecret secret = new AiSecret();
		secret.setId(1L);
		secret.setTenantId("000000");
		when(secrets.authenticate(anyString())).thenReturn(secret);
		doThrow(new RuntimeException("v1"))
			.when(quotas).assertWithinQuota(anyString(), anyLong());

		HttpServletRequest request = mock(HttpServletRequest.class);
		when(request.getHeader("Authorization")).thenReturn("tok-a");
		when(request.getRemoteAddr()).thenReturn("127.0.0.1");

		AiOpenApiController controller = new AiOpenApiController(
			secrets, mock(AiModelBizService.class), quotas,
			mock(AiSettlementService.class), mock(AiLlmClient.class), new ObjectMapper(),
			new com.mugsun.boot.ai.support.OpenApiGate(mock(com.mugsun.boot.ratelimit.RedisRateLimiter.class)));

		assertThatThrownBy(() -> controller.chatCompletions(request, "{}"))
			.isInstanceOf(ServiceException.class)
			.hasMessage("OpenAPI 调用失败，请稍后重试");
	}

	@Test
	@DisplayName("ServiceException 业务异常保留原始提示语")
	void preservesServiceExceptionMessage() {
		AiSecretBizService secrets = mock(AiSecretBizService.class);
		AiQuotaBizService quotas = mock(AiQuotaBizService.class);
		AiSecret secret = new AiSecret();
		secret.setId(1L);
		secret.setTenantId("000000");
		when(secrets.authenticate(anyString())).thenReturn(secret);
		doThrow(new ServiceException("本月调用额度已用完"))
			.when(quotas).assertWithinQuota(anyString(), anyLong());

		HttpServletRequest request = mock(HttpServletRequest.class);
		when(request.getHeader("Authorization")).thenReturn("tok-a");
		when(request.getRemoteAddr()).thenReturn("127.0.0.1");

		AiOpenApiController controller = new AiOpenApiController(
			secrets, mock(AiModelBizService.class), quotas,
			mock(AiSettlementService.class), mock(AiLlmClient.class), new ObjectMapper(),
			new com.mugsun.boot.ai.support.OpenApiGate(mock(com.mugsun.boot.ratelimit.RedisRateLimiter.class)));

		assertThatThrownBy(() -> controller.chatCompletions(request, "{}"))
			.isInstanceOf(ServiceException.class)
			.hasMessage("本月调用额度已用完");
	}
}
