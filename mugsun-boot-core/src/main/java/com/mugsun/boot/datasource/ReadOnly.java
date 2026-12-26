package com.mugsun.boot.datasource;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明式读写分离只读路由注解：标注在 Service / Controller 类或查询方法上，
 * 在已启用只读副本（{@code mugsun.datasource.read-replica.enabled=true}）且未处于写事务/租户独立库上下文时，
 * 自动将 MyBatis-Flex 查询路由至只读副本数据源；未配置副本或副本不可用时无感回落主库。
 */
@Documented
@Target({ElementType.METHOD, ElementType.TYPE})
@Retention(RetentionPolicy.RUNTIME)
public @interface ReadOnly {

	/** 指定副本数据源键（留空则在已注册的副本池间轮询均衡） */
	String replica() default "";
}
