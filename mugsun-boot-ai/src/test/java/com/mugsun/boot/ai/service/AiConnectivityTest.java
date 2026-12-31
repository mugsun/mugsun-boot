package com.mugsun.boot.ai.service;

import com.mugsun.boot.ai.AiModuleService;
import com.mugsun.boot.ai.controller.AiChannelController;
import com.mugsun.boot.ai.controller.AiModelController;
import com.mugsun.boot.ai.entity.AiChannelBind;
import com.mugsun.boot.ai.entity.AiModel;
import com.mugsun.boot.ai.mapper.AiChannelBindMapper;
import com.mugsun.boot.ai.mapper.AiModelMapper;
import com.mugsun.boot.ai.support.AiLlmClient;
import com.mugsun.boot.ai.support.AiOutboundProperties;
import com.mugsun.boot.ai.support.OutboundWebClientFactory;
import com.mugsun.boot.support.TestJson;
import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.exception.ServiceException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AiConnectivityTest {
	private static final String UNTRUSTED = "Bearer k1 API-Key: s1 http://localhost/?token=v1&secret=r1";
	private final AiModuleService module = mock(AiModuleService.class);
	private final AiOutboundProperties outbound = mock(AiOutboundProperties.class);

	@Test
	void probeUpdatesActivationAndNeverEchoesExceptionText() {
		var mapper = mock(AiModelMapper.class);
		var model = new AiModel();
		model.setProvider("custom");
		model.setModelName("m1");
		when(mapper.selectOneById(1L)).thenReturn(model);
		var client = mock(AiLlmClient.class);
		when(client.probe(model)).thenReturn(true, false)
			.thenThrow(new IllegalStateException(UNTRUSTED + "\n" + "x".repeat(400)));
		var controller = new AiModelController(new AiModelBizService(module, mapper, client, outbound));
		var ok = controller.test(null, Map.of("id", 1));
		check(ok, true, "custom", "m1");
		assertThat(ok.getData()).containsEntry("activateFlag", 1);
		var failed = controller.test("1", null);
		check(failed, false, "custom", "m1");
		assertThat(failed.getData()).containsEntry("activateFlag", 0);
		check(controller.test("1", null), false, "custom", "m1");
	}

	@Test
	void debugKeepsLegacyFieldsAndDiscardsUntrustedReplyAndTransportErrors() {
		var mapper = mock(AiChannelBindMapper.class);
		var bind = new AiChannelBind();
		bind.setId(1L);
		bind.setParamsSample("http://localhost");
		bind.setChannelCode("wecom");
		when(mapper.selectOneById(1L)).thenReturn(bind);
		when(outbound.guard("http://localhost")).thenReturn("http://localhost");
		var clients = mock(OutboundWebClientFactory.class);
		when(clients.create()).thenReturn(reply("{\"errcode\":0}"),
			reply("{\"errcode\":1,\"errmsg\":\"" + UNTRUSTED + "\"}"))
			.thenThrow(new IllegalStateException(UNTRUSTED));
		var controller = new AiChannelController(new AiChannelBizService(module, mapper, outbound, clients));
		var ok = controller.debug("1", null);
		check(ok, true, "wecom", "1");
		assertThat(ok.getData()).containsEntry("sent", true).containsEntry("httpStatus", 200)
			.containsKeys("alias", "content", "channelCode", "httpSent", "errorCode", "httpResp");
		var refused = controller.debug(null, Map.of("id", 1));
		check(refused, false, "wecom", "1");
		assertThat(refused.getData()).containsEntry("errorCode", "1").containsEntry("httpSent", true);
		check(controller.debug("1", null), false, "wecom", "1");
		bind.setStatus(0);
		var disabled = controller.debug("1", null);
		check(disabled, false, "wecom", "1");
		assertThat(disabled.getData()).containsEntry("httpSent", false);
	}

	@Test
	void rejectedOrUnparseableAddressKeepsDiagnosticBodyAndCannotSend() {
		var mapper = mock(AiChannelBindMapper.class);
		var bind = new AiChannelBind();
		bind.setId(1L);
		bind.setChannelCode("webhook");
		String url = "http://localhost/?token=v1&secret=r1";
		bind.setParamsSample(url);
		when(mapper.selectOneById(1L)).thenReturn(bind);
		when(outbound.guard(url)).thenThrow(new ServiceException(UNTRUSTED))
			.thenThrow(new IllegalStateException(UNTRUSTED + "\n\tat v1.s1()"));
		var clients = mock(OutboundWebClientFactory.class);
		var controller = new AiChannelController(new AiChannelBizService(module, mapper, outbound, clients));
		for (int i = 0; i < 2; i++) {
			var failed = controller.debug("1", null);
			check(failed, false, "webhook", "1");
			assertThat(failed.getData()).containsEntry("httpSent", false).containsEntry("httpStatus", 0)
				.containsEntry("sent", false).containsEntry("httpResp", "");
		}
		verifyNoInteractions(clients);
	}

	private static WebClient reply(String json) {
		return WebClient.builder().exchangeFunction(request ->
			Mono.just(ClientResponse.create(HttpStatus.OK).body(json).build())).build();
	}

	private static void check(R<Map<String, Object>> result, boolean ok, String provider, String model) {
		var data = result.getData();
		assertThat(result.isSuccess()).isEqualTo(ok);
		assertThat(result.getCode()).isEqualTo(ok ? 200 : 400);
		assertThat(data).containsEntry("ok", ok).containsEntry("success", ok)
			.containsEntry("provider", provider).containsEntry("model", model);
		assertThat((Long) data.get("latencyMs")).isNotNegative();
		assertThat(Instant.parse((String) data.get("checkedAt"))).isNotNull();
		assertThat(result.getMsg()).isEqualTo(data.get("message"));
		assertThat(data.get("errorSummary")).isEqualTo(ok ? "" : result.getMsg());
		assertThat(result.getMsg()).isNotBlank().hasSizeLessThanOrEqualTo(200);
		var json = TestJson.prodJsonMapper().valueToTree(result);
		assertThat(json.path("code").asInt()).isEqualTo(ok ? 200 : 400);
		assertThat(json.path("success").isBoolean()).isTrue();
		assertThat(json.path("success").asBoolean()).isEqualTo(ok);
		var body = json.path("data");
		assertThat(body.path("ok").isBoolean()).isTrue();
		assertThat(body.path("success").isBoolean()).isTrue();
		assertThat(body.path("ok").asBoolean()).isEqualTo(ok);
		assertThat(body.path("success").asBoolean()).isEqualTo(ok);
		assertThat(body.path("latencyMs").isIntegralNumber()).isTrue();
		assertThat(body.path("latencyMs").asLong()).isEqualTo(data.get("latencyMs"));
		for (String field : new String[]{"provider", "model", "checkedAt", "errorSummary", "message"}) {
			assertThat(body.path(field).isString()).as(field).isTrue();
			assertThat(body.path(field).asText()).isEqualTo(data.get(field));
		}
		assertThat(json.path("msg").asText()).isEqualTo(data.get("message"));
		assertThat(json.toString()).doesNotContain("Bearer", "API-Key", "token=", "secret=", "k1", "s1",
			"v1", "r1", "localhost", "Exception", "stackTrace", "\\n\\tat");
	}
}
