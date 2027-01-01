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

import com.mugsun.boot.datasource.spi.TenantDatasourceConfig.Revision;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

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

	@Override
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public Map<String, Revision> enabledVersions() {
		return TenantContext.ignore(() -> datasourceMapper.selectListByQuery(datasourceMapper.enabledVersions()))
			.stream().collect(Collectors.toMap(SysTenantDatasource::getTenantCode, LocalTenantDatasourceLookupPort::revision));
	}

	@Override
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public Revision enabledVersion(String code) {
		SysTenantDatasource row = TenantContext.ignore(() ->
			datasourceMapper.selectOneByQuery(datasourceMapper.enabledVersions().eq("tenant_code", code)));
		return row == null ? null : revision(row);
	}

	private static Revision revision(SysTenantDatasource row) {
		return new Revision(row.getId(), row.getConfigVersion());
	}

	@Override
	@Transactional(propagation = Propagation.REQUIRES_NEW)
	public TenantDatasourceConfig findEnabled(String code) {
		return toConfig(TenantContext.ignore(() -> datasourceMapper.selectOneByQuery(
			QueryWrapper.create().eq("status", 1).eq("tenant_code", code))));
	}

	/** 实体转纯配置快照（委托 {@link SysTenantDatasource#toConfig(SysTenantDatasource)}） */
	public static TenantDatasourceConfig toConfig(SysTenantDatasource entity) {
		return SysTenantDatasource.toConfig(entity);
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
							+ " SET ds_password = ?, config_version = config_version + 1 WHERE id = ? AND ds_password = ?",
						cipher, r.get("id"), raw));
					log.info("回填加密租户数据源密码：id={}", r.get("id"));
				}
			}
		} catch (Exception e) {
			log.warn("存量数据源密码加密回填失败：{}", e.getMessage());
		}
	}
}
