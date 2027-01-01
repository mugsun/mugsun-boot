package com.mugsun.boot.ai.controller;

import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.exception.NotPermissionException;
import cn.dev33.satoken.exception.NotRoleException;
import com.mugsun.boot.common.web.DirectResponse;
import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.exception.ForbiddenException;
import com.mugsun.core.tool.exception.ServiceException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.Set;

/** 建流前的失败直接写 JSON，避免 Accept: text/event-stream 使错误响应再次协商失败。 */
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(assignableTypes = AiChatController.class)
public class AiChatSseExceptionAdvice {

	private static final Logger log = LoggerFactory.getLogger(AiChatSseExceptionAdvice.class);
	private final ObjectMapper mapper;

	public AiChatSseExceptionAdvice(ObjectMapper mapper) {
		this.mapper = mapper;
	}

	// 异常处理器若声明 produces，Spring 会用它重写原请求的可生产类型，导致普通 JSON 请求误判。
	@ExceptionHandler(Exception.class)
	public void handle(Exception error, HttpServletRequest request, HttpServletResponse response) throws IOException {
		if (response.isCommitted()) {
			log.debug("AI SSE error={} committed=true status={}", error.getClass().getSimpleName(), response.getStatus());
			return;
		}
		HttpStatus status;
		String message;
		if (error instanceof NotLoginException) {
			status = HttpStatus.UNAUTHORIZED;
			message = "登录已失效，请重新登录";
		} else if (error instanceof ForbiddenException || error instanceof NotPermissionException
			|| error instanceof NotRoleException) {
			status = HttpStatus.FORBIDDEN;
			message = error instanceof ForbiddenException && error.getMessage() != null && !error.getMessage().isBlank()
				? error.getMessage() : "无权访问此对话";
		} else if (error instanceof ServiceException) {
			status = HttpStatus.BAD_REQUEST;
			message = error.getMessage();
		} else if (error instanceof HttpMessageNotReadableException) {
			status = HttpStatus.BAD_REQUEST;
			message = "对话请求格式错误";
		} else {
			status = HttpStatus.INTERNAL_SERVER_ERROR;
			message = "对话服务异常，请稍后重试";
		}
		boolean sse = isSse(request);
		// 普通 JSON 接口的业务失败沿用 HTTP 200 + code 400。
		int httpStatus = !sse && status == HttpStatus.BAD_REQUEST && error instanceof ServiceException
			? HttpStatus.OK.value() : status.value();
		log.debug("AI chat sse={} status={} error={}", sse, httpStatus, error.getClass().getSimpleName());
		R<Void> body = R.fail(DirectResponse.msg(request, message));
		body.setCode(status.value());
		response.setStatus(httpStatus);
		response.setContentType("application/json;charset=UTF-8");
		mapper.writeValue(response.getOutputStream(), body);
	}

	private static boolean isSse(HttpServletRequest request) {
		// 异常解析时 produces 可能已被清除，仍可从原路由方法的返回类型识别 SSE。
		Object handler = request.getAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE);
		Object produces = request.getAttribute(HandlerMapping.PRODUCIBLE_MEDIA_TYPES_ATTRIBUTE);
		return (handler instanceof HandlerMethod hm && SseEmitter.class.isAssignableFrom(hm.getMethod().getReturnType()))
			|| (produces instanceof Set<?> types && types.contains(MediaType.TEXT_EVENT_STREAM));
	}
}
