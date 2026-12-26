package com.mugsun.boot.security.spi;

/**
 * 接口权限规则条目（纯数据对象，零实体依赖）。
 */
public record ApiScopeRuleEntry(
	Long id,
	String scopeName,
	String scopePath
) {
}
