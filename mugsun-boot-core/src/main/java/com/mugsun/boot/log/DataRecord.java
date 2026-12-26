package com.mugsun.boot.log;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明式实体变更审计：标注于 MyBatis-Flex 实体类上，结合 {@link AuditField} 与
 * {@link DataRecordEntityListener} 在插入/更新时自动生成脱敏字段级 diff 并写入 {@code sys_data_audit}。
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface DataRecord {

	/** 审计记录的业务表名；留空时自动取自 MyBatis-Flex {@code @Table} 注解 */
	String table() default "";

	/** 业务模块中文说明（可选） */
	String module() default "";

	/** 永远不进入审计前后镜像的敏感/内部字段名 */
	String[] ignoreFields() default {
		"password", "secretKey", "accessKey", "secret",
		"idCardHash", "idCardBidx", "phoneHash", "phoneBidx"
	};
}
