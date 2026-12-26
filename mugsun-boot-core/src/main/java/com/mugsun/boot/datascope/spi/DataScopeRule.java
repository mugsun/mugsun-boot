package com.mugsun.boot.datascope.spi;

/**
 * 启用中的数据权限受控表规则条目（纯数据对象，零实体依赖）。
 */
public record DataScopeRule(
	String tableName,
	String deptColumn,
	String userColumn,
	Integer scopeType
) {
}
