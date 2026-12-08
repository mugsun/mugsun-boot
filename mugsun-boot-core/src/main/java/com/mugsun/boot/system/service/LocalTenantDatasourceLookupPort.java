package com.mugsun.boot.system.service;

import com.mugsun.boot.common.crypto.Sm4Util;
import com.mugsun.boot.config.BizTables;
import com.mugsun.boot.datasource.entity.SysTenantDatasource;
import com.mugsun.boot.datasource.mapper.SysTenantDatasourceMapper;
import com.mugsun.boot.datasource.spi.TenantDatasourceConfig;
import com.mugsun.boot.datasource.spi.TenantDatasourceLookupPort;
import com.mugsun.boot.tenant.TenantContext;
import com.mybatisflex.core.query.QueryWrapper;
import com.mybatisflex.core.row.Db;
import com.mybatisflex.core.row.Row;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 租户独立数据源配置本地查库实现：单体版与微服务 system 服务内生效。
 */
@Service
public class LocalTenantDatasourceLookupPort implements TenantDatasourceLookupPort {

	private static final Logger log = LoggerFactory.getLogger(LocalTenantDatasourceLookupPort.class);

	private final SysTenantDatasourceMapper datasourceMapper;

	public LocalTenantDatasourceLookupPort(SysTenantDatasourceMapper datasourceMapper) {
		this.datasourceMapper = datasourceMapper;
	}

	@Override
	public List<TenantDatasourceConfig> listEnabled() {
		List<SysTenantDatasource> rows = TenantContext.ignore(() ->
			datasourceMapper.selectListByQuery(QueryWrapper.create().eq("status", 1)));
		return rows.stream().map(LocalTenantDatasourceLookupPort::toConfig).toList();
	}

	/** 实体转纯配置快照（供同进程控制器注册运行时池复用） */
	public static TenantDatasourceConfig toConfig(SysTenantDatasource entity) {
		if (entity == null) {
			return null;
		}
		return new TenantDatasourceConfig(
			entity.getTenantCode(),
			entity.getIsolationType(),
			entity.getDsUrl(),
			entity.getDsUsername(),
			entity.getDsPassword(),
			entity.getSchemaName()
		);
	}

	@Override
	public void encryptLegacyPasswords() {
		try {
			List<Row> rows = TenantContext.ignore(() ->
				Db.selectListBySql("SELECT id, ds_password FROM " + BizTables.of("sys_tenant_datasource")
					+ " WHERE is_deleted = 0"));
			for (Row r : rows) {
				String raw = r.getString("ds_password");
				if (raw == null || raw.isEmpty() || Sm4Util.looksLikeCipher(raw)) {
					continue;
				}
				String cipher = Sm4Util.encrypt(raw);
				if (cipher != null) {
					TenantContext.ignore(() -> Db.updateBySql(
						"UPDATE " + BizTables.of("sys_tenant_datasource")
							+ " SET ds_password = ? WHERE id = ?", cipher, r.get("id")));
					log.info("回填加密租户数据源密码：id={}", r.get("id"));
				}
			}
		} catch (Exception e) {
			log.warn("存量数据源密码加密回填失败：{}", e.getMessage());
		}
	}
}
