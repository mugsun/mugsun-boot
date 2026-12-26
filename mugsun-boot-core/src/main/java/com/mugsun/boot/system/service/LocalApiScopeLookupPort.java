package com.mugsun.boot.system.service;

import com.mugsun.boot.common.perm.ApiScopeIndex;
import com.mugsun.boot.security.spi.ApiScopeLookupPort;
import com.mugsun.boot.security.spi.ApiScopeRuleEntry;
import com.mugsun.boot.security.spi.ApiScopeSnapshot;
import com.mugsun.boot.system.entity.SysApiScope;
import com.mugsun.boot.system.entity.SysRole;
import com.mugsun.boot.system.entity.SysRoleApiScope;
import com.mugsun.boot.tenant.TenantContext;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 接口权限规则本地查库实现：单体版与微服务 system 服务内生效。
 */
@Service
public class LocalApiScopeLookupPort implements ApiScopeLookupPort {

	private final ApiScopeService apiScopeService;

	public LocalApiScopeLookupPort(ApiScopeService apiScopeService) {
		this.apiScopeService = apiScopeService;
	}

	@Override
	public ApiScopeSnapshot loadSnapshot() {
		return TenantContext.ignore(() -> {
			List<SysApiScope> rows = apiScopeService.listEnabled();
			List<SysRoleApiScope> links = apiScopeService.listAllRoleLinks();
			Map<Long, SysRole> roles = new HashMap<>();
			for (SysRole role : apiScopeService.listAllRoles()) {
				roles.put(role.getId(), role);
			}
			Map<Long, Set<String>> grants = new HashMap<>();
			for (SysRoleApiScope link : links) {
				SysRole role = roles.get(link.getRoleId());
				if (role == null || role.getRoleCode() == null) {
					continue;
				}
				grants.computeIfAbsent(link.getApiScopeId(), key -> new HashSet<>())
					.add(ApiScopeIndex.grantKey(role.getTenantId(), role.getRoleCode()));
			}
			List<ApiScopeRuleEntry> rules = rows.stream()
				.filter(row -> row.getScopePath() != null)
				.map(row -> new ApiScopeRuleEntry(row.getId(), row.getScopeName(), row.getScopePath()))
				.toList();
			return new ApiScopeSnapshot(rules, grants);
		});
	}
}
