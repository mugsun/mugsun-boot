package com.mugsun.boot.system.spi;

import java.util.List;

/**
 * 现代无状态报表数据集元信息（供设计端下拉选择、列定义与导出表头使用）。
 */
public record ReportDatasetMeta(
	String key,
	String label,
	String category,
	String description,
	List<String> columns
) {
}
