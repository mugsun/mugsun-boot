package com.mugsun.boot.datascope.spi;

import java.util.List;
import java.util.Set;

/**
 * 预解析的用户数据权限上下文快照（纯数据对象，零实体依赖）。
 */
public record UserDataScope(
	Long userId,
	Long deptId,
	Set<Integer> scopes,
	List<Long> customDeptIds,
	List<Long> subtreeDeptIds,
	List<String> customSqls
) {
}
