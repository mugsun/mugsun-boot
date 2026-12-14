package com.mugsun.boot.system.service;

import com.mugsun.boot.system.entity.SysTenant;
import com.mugsun.boot.system.mapper.SysTenantMapper;
import com.mugsun.boot.system.mapper.SysUserMapper;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.boot.tenant.entity.SysTenantPackage;
import com.mugsun.boot.tenant.mapper.SysTenantPackageMapper;
import com.mugsun.boot.tenant.spi.TenantLookupPort;
import com.mugsun.boot.tenant.spi.TenantSnapshot;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 租户与套餐元数据本地查库实现：单体版与微服务 system 服务内生效。
 */
@Service
public class LocalTenantLookupPort implements TenantLookupPort {

	private final SysTenantMapper tenantMapper;
	private final SysTenantPackageMapper packageMapper;
	private final SysUserMapper userMapper;

	public LocalTenantLookupPort(SysTenantMapper tenantMapper, SysTenantPackageMapper packageMapper,
								 SysUserMapper userMapper) {
		this.tenantMapper = tenantMapper;
		this.packageMapper = packageMapper;
		this.userMapper = userMapper;
	}

	@Override
	public TenantSnapshot findByCode(String tenantCode) {
		if (tenantCode == null || tenantCode.isBlank()) {
			return null;
		}
		SysTenant tenant = TenantContext.ignore(() ->
			tenantMapper.selectOneByQuery(QueryWrapper.create().eq("tenant_code", tenantCode)));
		if (tenant == null) {
			return null;
		}
		return new TenantSnapshot(
			tenant.getTenantCode(),
			tenant.getTenantName(),
			tenant.getStatus(),
			tenant.getExpireTime(),
			tenant.getPackageId(),
			tenant.getAccountCount(),
			tenant.getCaptchaEnabled(),
			tenant.getCaptchaTypes()
		);
	}

	@Override
	public boolean activeTenantExists(String tenantCode) {
		if (tenantCode == null || tenantCode.isBlank()) {
			return false;
		}
		Long n = TenantContext.ignore(() ->
			tenantMapper.selectCountByQuery(QueryWrapper.create().eq("tenant_code", tenantCode)));
		return n != null && n > 0;
	}

	@Override
	public Set<String> findPackageMenuKeys(Long packageId) {
		if (packageId == null) {
			return null;
		}
		SysTenantPackage pkg = packageMapper.selectOneById(packageId);
		// 套餐不存在或已停用返回 null（不可用），与「启用但一个菜单都没勾」的空集区分开
		if (pkg == null || !Integer.valueOf(1).equals(pkg.getStatus())) {
			return null;
		}
		if (pkg.getMenuKeys() == null || pkg.getMenuKeys().isBlank()) {
			return Set.of();
		}
		return Arrays.stream(pkg.getMenuKeys().split(","))
			.map(String::trim).filter(s -> !s.isEmpty()).collect(Collectors.toSet());
	}

	@Override
	public long countUsers(String tenantCode) {
		if (tenantCode == null || tenantCode.isBlank()) {
			return 0L;
		}
		return TenantContext.execute(tenantCode, () -> userMapper.selectCountByQuery(QueryWrapper.create()));
	}

	@Override
	public Map<String, String> listTenantNames() {
		List<SysTenant> rows = TenantContext.ignore(() -> tenantMapper.selectListByQuery(QueryWrapper.create()));
		Map<String, String> names = new HashMap<>();
		for (SysTenant t : rows) {
			if (t.getTenantCode() != null && t.getTenantName() != null && !t.getTenantName().isBlank()) {
				names.put(t.getTenantCode(), t.getTenantName().trim());
			}
		}
		return names;
	}
}
