package com.mugsun.boot.common.crypto;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明加密/敏感字段的 HMAC-SM3 盲索引配置，替代 SM4-ECB 实现等值与模糊检索。
 * <ul>
 *   <li>{@code exact=true}：维护 {@code <field>Hash} 列的 64 位 hex HMAC-SM3 精确哈希；</li>
 *   <li>{@code ngram>0}：维护 {@code <field>Bidx} 列的滑动 n-gram HMAC-SM3 盲索引令牌串（默认 3-gram）。</li>
 * </ul>
 */
@Target(ElementType.FIELD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface SearchableField {

	/** 是否生成精确等值哈希（对应 {@code <field>Hash}） */
	boolean exact() default true;

	/** 模糊查询 n-gram 长度（<=0 表示不生成模糊盲索引，默认 3） */
	int ngram() default 3;

	/** 对应的精确哈希列名（用于元信息说明，默认由字段名推导） */
	String hashColumn() default "";

	/** 对应的模糊盲索引列名（用于元信息说明，默认由字段名推导） */
	String bidxColumn() default "";
}
