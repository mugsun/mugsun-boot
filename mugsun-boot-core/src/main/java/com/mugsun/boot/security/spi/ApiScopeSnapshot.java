package com.mugsun.boot.security.spi;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 接口权限全量规则快照：包含启用中的规则清单与每条规则对应的「租户:角色编码」授权集合。
 */
public record ApiScopeSnapshot(
	List<ApiScopeRuleEntry> rules,
	Map<Long, Set<String>> grants
) {
}
