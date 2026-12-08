package com.mugsun.boot.log;

import com.mugsun.boot.demo.LogDataSourceRouter;
import com.mugsun.boot.log.entity.SysUsualLog;
import com.mugsun.boot.log.mapper.SysUsualLogMapper;
import com.mugsun.boot.log.spi.UsualLogEntry;
import com.mugsun.boot.log.spi.UsualLogSink;
import com.mugsun.boot.tenant.TenantContext;
import org.springframework.stereotype.Service;

/**
 * 通用日志本地落库实现：单体版与微服务日志服务内生效。
 */
@Service
public class LocalUsualLogSink implements UsualLogSink {

	private final SysUsualLogMapper logMapper;
	private final LogDataSourceRouter logRouter;

	public LocalUsualLogSink(SysUsualLogMapper logMapper, LogDataSourceRouter logRouter) {
		this.logMapper = logMapper;
		this.logRouter = logRouter;
	}

	@Override
	public void record(UsualLogEntry entry) {
		if (entry == null) {
			return;
		}
		SysUsualLog row = new SysUsualLog();
		row.setTenantId(entry.tenantId());
		row.setLogLevel(entry.logLevel());
		row.setLogId(entry.logId());
		row.setLogData(entry.logData());
		row.setRequestUri(entry.requestUri());
		row.setMethod(entry.method());
		row.setRemoteIp(entry.remoteIp());
		row.setUserAgent(entry.userAgent());
		String tenant = entry.tenantId();
		logRouter.write(() -> {
			if (tenant != null && !tenant.isBlank()) {
				TenantContext.execute(tenant, () -> logMapper.insert(row));
			} else {
				logMapper.insert(row);
			}
		});
	}
}
