package com.mugsun.boot.system.spi;

/**
 * 系统参数读写扩展点：单体版直连 sys_param 表，微服务版经内部接口向 system 服务读写。
 */
public interface ParamLookupPort {

	/** 按参数键读取参数值；不存在返回 {@code null} */
	String getValue(String paramKey);

	/** 写入或更新参数值（存在即更新，不存在插入） */
	void upsertValue(String paramKey, String paramValue);
}
