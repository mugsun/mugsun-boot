package com.mugsun.boot.log;

import com.mugsun.boot.log.entity.SysDataAudit;
import com.mugsun.boot.log.mapper.SysDataAuditMapper;
import com.mugsun.boot.log.spi.DataAuditEntry;
import com.mugsun.boot.log.spi.DataAuditSink;
import org.springframework.stereotype.Service;

/**
 * 数据变更审计本地落库实现：单体版与微服务日志服务内生效。
 */
@Service
public class LocalDataAuditSink implements DataAuditSink {

	private final SysDataAuditMapper auditMapper;

	public LocalDataAuditSink(SysDataAuditMapper auditMapper) {
		this.auditMapper = auditMapper;
	}

	@Override
	public void record(DataAuditEntry entry) {
		if (entry == null) {
			return;
		}
		SysDataAudit audit = new SysDataAudit();
		audit.setBizTable(entry.bizTable());
		audit.setBizId(entry.bizId());
		audit.setBeforeData(entry.beforeData());
		audit.setAfterData(entry.afterData());
		audit.setChangeContent(entry.changeContent());
		audit.setOperator(entry.operator());
		audit.setAction(entry.action());
		audit.setHttpMethod(entry.httpMethod());
		audit.setRequestPath(entry.requestPath());
		audit.setClientIp(entry.clientIp());
		auditMapper.insertSelective(audit);
	}
}
