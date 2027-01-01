package com.mugsun.boot.datasource;

import com.mugsun.core.tool.exception.ServiceException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

@ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
public final class TenantDatasourceUnavailableException extends ServiceException {
	public TenantDatasourceUnavailableException() {
		super("租户独立数据源暂不可用，请稍后重试");
	}
}
