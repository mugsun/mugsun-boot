package com.mugsun.boot.datasource;

import com.mugsun.core.tool.api.R;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TenantDatasourceExceptionAdvice {
	@ExceptionHandler(TenantDatasourceUnavailableException.class)
	public ResponseEntity<R<Void>> unavailable(TenantDatasourceUnavailableException ex) {
		return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(R.fail(ex.getMessage()));
	}
}
