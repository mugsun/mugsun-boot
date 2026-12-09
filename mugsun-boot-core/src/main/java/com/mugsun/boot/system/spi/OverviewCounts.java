package com.mugsun.boot.system.spi;

/**
 * 工作台概览统计计数（用户、部门、角色），按租户口径汇总。
 */
public record OverviewCounts(long userCount, long deptCount, long roleCount) {
}
