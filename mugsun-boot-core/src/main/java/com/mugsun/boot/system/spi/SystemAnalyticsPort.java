package com.mugsun.boot.system.spi;

import java.util.List;
import java.util.Map;

/**
 * 系统域聚合统计与报表数据集查询端口。
 * <p>单体版由 {@code LocalSystemAnalyticsPort} 直查系统表；微服务版由工作台与报表服务经内部接口调用 system，
 * 使 desk / report 服务可独立物理分库且无跨库 SQL。
 */
public interface SystemAnalyticsPort {

	/** 查询工作台概览计数（tenantId 为 null 时按全平台统计） */
	OverviewCounts overviewCounts(String tenantId);

	/** 返回全部已注册的白名单数据集元信息 */
	List<ReportDatasetMeta> listDatasets();

	/** 判断数据集标识是否已注册 */
	boolean supportsDataset(String key);

	/** 执行白名单聚合数据集查询（无状态、参数化、租户隔离） */
	List<Map<String, Object>> queryDataset(String key, String tenantId, Map<String, String> filters);

	/** 按表单标识与租户查询可用表单定义（本租户优先，回退平台默认租户） */
	FormSchemaSnapshot findActiveForm(String formKey, String tenantId);
}
