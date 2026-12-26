package com.mugsun.boot.security.xss;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 跳过全局 XSS 入站防护：用于自行使用 {@link com.mugsun.boot.security.RichTextSanitizer}
 * 处理富文本的接口，或需原样接收 XML/KML/代码/SQL 的接口。
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface XssIgnore {
}
