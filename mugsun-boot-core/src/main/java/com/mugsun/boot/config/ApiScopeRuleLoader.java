package com.mugsun.boot.config;

import com.mugsun.boot.common.perm.ApiScopeIndex;
import com.mugsun.boot.security.spi.ApiScopeLookupPort;
import com.mugsun.boot.security.spi.ApiScopeSnapshot;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 启动后把启用中的接口权限和角色授权装进内存。
 */
@Component
@Order(21)
public class ApiScopeRuleLoader implements CommandLineRunner {

	private final ApiScopeLookupPort lookupPort;

	public ApiScopeRuleLoader(ApiScopeLookupPort lookupPort) {
		this.lookupPort = lookupPort;
	}

	@Override
	public void run(String... args) {
		reload();
	}

	public void reload() {
		ApiScopeSnapshot snapshot = lookupPort.loadSnapshot();
		if (snapshot == null) {
			// 没加载到（远端实现返回 null 表示这次没取到）：保持未加载态，
			// 守卫会拒绝而非放行；不能用空清单覆盖，否则「没加载」被伪装成「已加载且无规则」
			return;
		}
		List<ApiScopeIndex.Rule> rules = (snapshot.rules() == null ? List.<com.mugsun.boot.security.spi.ApiScopeRuleEntry>of() : snapshot.rules())
			.stream()
			.filter(row -> row.scopePath() != null)
			.map(row -> new ApiScopeIndex.Rule(row.id(), row.scopeName(), row.scopePath()))
			.toList();
		ApiScopeIndex.replace(rules, snapshot.grants() == null ? Map.of() : snapshot.grants());
	}
}
