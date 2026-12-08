package com.mugsun.boot.gen.dto;

/**
 * 规则/AI 建模草稿的表级候选结构（纯数据对象，与 {@code GenTable} JSON 字段一致，零实体依赖）。
 */
public record GenDraftTable(
	String tableName,
	String tableComment,
	String entityName,
	String businessName,
	String moduleName,
	String functionName,
	String functionAuthor,
	String basePackage,
	String genType,
	String tplCategory
) {
}
