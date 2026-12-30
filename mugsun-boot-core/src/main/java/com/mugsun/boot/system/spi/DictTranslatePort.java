package com.mugsun.boot.system.spi;

/**
 * 数据字典值翻译端口（SPI）：解耦审计域 {@code AuditDiffService} 对 {@code system.service.DictService} 的反向依赖。
 */
@FunctionalInterface
public interface DictTranslatePort {

	/** 按字典编码与键值翻译为展示标签；无匹配时原样返回键值 */
	String translate(String code, String value);
}
