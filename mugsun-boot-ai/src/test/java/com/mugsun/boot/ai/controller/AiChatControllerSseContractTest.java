package com.mugsun.boot.ai.controller;

import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.exception.NotPermissionException;
import cn.dev33.satoken.exception.NotRoleException;
import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.ai.service.AiChatBizService;
import com.mugsun.boot.security.LoginAuthInterceptor;
import com.mugsun.boot.support.TestJson;
import com.mugsun.core.tool.exception.ForbiddenException;
import com.mugsun.core.tool.exception.ServiceException;
import com.mugsun.core.web.handler.ErrorLogListener;
import com.mugsun.core.web.handler.GlobalExceptionHandler;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AiChatControllerSseContractTest {

	private static final String BASE = "/system/ai/chat";
	private final AiChatBizService chat = mock(AiChatBizService.class);
	private final GlobalExceptionHandler global =
		new GlobalExceptionHandler(new StaticListableBeanFactory().getBeanProvider(ErrorLogListener.class));
	private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new AiChatController(chat))
		.setControllerAdvice(global, new AiChatSseExceptionAdvice(TestJson.prodJsonMapper())).build();

	@Test
	void unauthenticatedStreamReturnsJsonEvenWhenOnlySseIsAccepted() throws Exception {
		var guarded = MockMvcBuilders.standaloneSetup(new AiChatController(chat))
			.addInterceptors(new LoginAuthInterceptor())
			.setControllerAdvice(global, new AiChatSseExceptionAdvice(TestJson.prodJsonMapper())).build();
		try (var stp = mockStatic(StpUtil.class)) {
			stp.when(StpUtil::checkLogin).thenThrow(NotLoginException.newInstance(
				"login", NotLoginException.NOT_TOKEN, "未登录", null));
			guarded.perform(post(BASE + "/stream").accept(MediaType.TEXT_EVENT_STREAM))
				.andExpect(status().isUnauthorized())
				.andExpect(content().contentType("application/json;charset=UTF-8"))
				.andExpect(jsonPath("$.code").value(401)).andExpect(jsonPath("$.msg").isNotEmpty());
			verifyNoInteractions(chat);
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {"*/*", "application/json, text/event-stream", "text/event-stream;q=0"})
	void jsonEndpointsKeepBusinessErrorInsideEnvelope(String accept) throws Exception {
		when(chat.stop("v1")).thenThrow(new ServiceException("v2"));
		mvc.perform(post(BASE + "/stop").param("requestId", "v1").header(HttpHeaders.ACCEPT, accept))
			.andExpect(status().isOk()).andExpect(jsonPath("$.code").value(400))
			.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
			.andExpect(jsonPath("$.msg").value("v2"));
		mvc.perform(post(BASE + "/receive").header(HttpHeaders.ACCEPT, accept))
			.andExpect(status().isOk()).andExpect(jsonPath("$.code").value(400))
			.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
			.andExpect(result -> assertThat(result.getResolvedException()).isInstanceOf(ServiceException.class));
	}

	@Test
	void eventStreamProducesContractWorksWithoutHandlerAttribute() throws Exception {
		var request = new MockHttpServletRequest();
		request.setAttribute(HandlerMapping.PRODUCIBLE_MEDIA_TYPES_ATTRIBUTE, Set.of(MediaType.TEXT_EVENT_STREAM));
		var response = new MockHttpServletResponse();
		new AiChatSseExceptionAdvice(TestJson.prodJsonMapper()).handle(new ServiceException("v1"), request, response);
		assertThat(response.getStatus()).isEqualTo(400);
		assertThat(response.getContentType()).startsWith(MediaType.APPLICATION_JSON_VALUE);
	}

	@Test
	void committedStreamIsNeverRewritten() throws Exception {
		var response = mock(HttpServletResponse.class);
		when(response.isCommitted()).thenReturn(true);
		var advice = new AiChatSseExceptionAdvice(TestJson.prodJsonMapper());
		advice.handle(new ServiceException("v1"), null, response);
		verify(response).isCommitted();
		verify(response).getStatus();
		verifyNoMoreInteractions(response);
	}

	@Test
	void streamRetainsSpecificForbiddenReason() throws Exception {
		when(chat.stream(7L, null, "v1", null, null)).thenThrow(new ForbiddenException("租户已停用"));
		mvc.perform(post(BASE + "/stream").accept(MediaType.TEXT_EVENT_STREAM)
				.contentType(MediaType.APPLICATION_JSON).content("{\"sessionId\":7,\"content\":\"v1\"}"))
			.andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403))
			.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
			.andExpect(jsonPath("$.msg").value("租户已停用"));
	}

	@Test
	void wildcardAcceptStillRecognizesStreamMapping() throws Exception {
		mvc.perform(post(BASE + "/stream").accept(MediaType.ALL))
			.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400));
	}

	@Test
	void synchronousFailureRetainsItsMessage() throws Exception {
		when(chat.stream(7L, null, "v1", null, null)).thenThrow(new ServiceException("v2"));
		mvc.perform(post(BASE + "/stream").accept(MediaType.TEXT_EVENT_STREAM)
				.contentType(MediaType.APPLICATION_JSON).content("{\"sessionId\":7,\"content\":\"v1\"}"))
			.andExpect(status().isBadRequest()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
			.andExpect(jsonPath("$.code").value(400)).andExpect(jsonPath("$.msg").value("v2"));
	}

	@Test
	void unexpectedStreamFailureReturnsJsonWithoutDetails() throws Exception {
		when(chat.stream(7L, null, "v1", null, null)).thenThrow(new IllegalStateException("v2"));
		mvc.perform(post(BASE + "/stream").accept(MediaType.TEXT_EVENT_STREAM)
				.contentType(MediaType.APPLICATION_JSON).content("{\"sessionId\":7,\"content\":\"v1\"}"))
			.andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value(500))
			.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
			.andExpect(jsonPath("$.msg").value("对话服务异常，请稍后重试"));
	}

	@Test
	void invalidRegenerationIsAlsoJson() throws Exception {
		mvc.perform(post(BASE + "/regenerate").accept(MediaType.TEXT_EVENT_STREAM))
			.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400))
			.andExpect(jsonPath("$.msg").isNotEmpty());
	}

	@Test
	void replayDenialsAreForbidden() throws Exception {
		when(chat.replay("v1")).thenThrow(new ForbiddenException("v1"),
			new NotPermissionException("v2"), new NotRoleException("v3"));
		for (int i = 0; i < 3; i++) {
			mvc.perform(get(BASE + "/replay").param("requestId", "v1").accept(MediaType.TEXT_EVENT_STREAM))
				.andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403));
		}
	}

	@Test
	void unexpectedFailureHidesImplementationDetails() throws Exception {
		when(chat.replay("v1")).thenThrow(new IllegalStateException("private-detail"));
		var result = mvc.perform(get(BASE + "/replay").param("requestId", "v1").accept(MediaType.TEXT_EVENT_STREAM))
			.andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value(500))
			.andExpect(jsonPath("$.msg").isNotEmpty()).andReturn();
		assertThat(result.getResponse().getContentAsString()).doesNotContain("private-detail");
	}

	@Test
	void normalStreamStillDeliversEvents() throws Exception {
		var stream = new SseEmitter();
		when(chat.stream(7L, null, "v1", null, null)).thenReturn(stream);
		var result = mvc.perform(post(BASE + "/stream").accept(MediaType.TEXT_EVENT_STREAM)
				.contentType(MediaType.APPLICATION_JSON).content("{\"sessionId\":7,\"content\":\"v1\"}"))
			.andExpect(request().asyncStarted()).andReturn();
		stream.send(SseEmitter.event().data("v2"));
		stream.complete();
		mvc.perform(asyncDispatch(result)).andExpect(status().isOk())
			.andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM));
		assertThat(result.getResponse().getContentAsString()).contains("data:v2");
	}
}
