package com.mugsun.boot.config;

import com.mugsun.boot.datascope.DataScopeRuleIndex;
import com.mugsun.boot.datascope.spi.DataScopeLookupPort;
import com.mugsun.boot.datascope.spi.DataScopeRule;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 启动后把启用中的数据权限规则装进内存，查询时不再查库。
 */
@Component
@Order(20)
public class DataScopeRuleLoader implements CommandLineRunner {

	private final DataScopeLookupPort lookupPort;

	public DataScopeRuleLoader(DataScopeLookupPort lookupPort) {
		this.lookupPort = lookupPort;
	}

	@Override
	public void run(String... args) {
		reload();
	}

	public void reload() {
		List<DataScopeRule> rows = lookupPort.listEnabledRules();
		if (rows == null) {
			// 没加载到（远端实现返回 null 表示这次没取到）：保持未加载态，引擎拒绝放行
			return;
		}
		DataScopeRuleIndex.replace(rows.stream()
			.map(row -> new DataScopeRuleIndex.Hit(
				row.tableName(), row.deptColumn(), row.userColumn(),
				row.scopeType() == null ? 1 : row.scopeType()))
			.toList());
	}
}
