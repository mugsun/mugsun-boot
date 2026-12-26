package com.mugsun.boot.security;

import com.mugsun.core.tool.api.R;
import com.mugsun.core.tool.api.ResultCode;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * KDF 并发限流异常处理：早于全局 ServiceException 处理器拦截，返回 HTTP 503 + Retry-After。
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class KdfBusyExceptionAdvice {

	@ExceptionHandler(KdfBusyException.class)
	public ResponseEntity<R<Void>> handleKdfBusy(KdfBusyException ex) {
		return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
			.header(HttpHeaders.RETRY_AFTER, "2")
			.body(R.fail(ResultCode.FAILURE, ex.getMessage()));
	}
}
