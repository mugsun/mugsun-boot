package com.mugsun.boot.gen.dto;

/**
 * 规则/AI 建模草稿的字段级候选结构（纯数据对象，与 {@code GenColumn} JSON 字段一致，零实体依赖）。
 */
public record GenDraftColumn(
	String columnName,
	String columnComment,
	String javaType,
	String javaField,
	String htmlType,
	Integer isPk,
	Integer isIncrement,
	Integer isRequired,
	Integer isInsert,
	Integer isEdit,
	Integer isList,
	Integer isQuery,
	String queryType,
	String dictType,
	Integer sort
) {
}
