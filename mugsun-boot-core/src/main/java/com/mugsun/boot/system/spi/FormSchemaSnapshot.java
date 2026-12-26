package com.mugsun.boot.system.spi;

/**
 * 已发布表单定义只读快照（供审批流节点绑定表单时跨域读取）。
 */
public record FormSchemaSnapshot(String name, String schema, String option) {
}
