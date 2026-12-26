package com.mugsun.boot.system.spi;

/**
 * 菜单存在性校验扩展点：解耦代码生成方案对本地菜单表的直连。
 */
@FunctionalInterface
public interface MenuCheckPort {

	/** 指定编号的菜单是否存在 */
	boolean exists(Long id);
}
