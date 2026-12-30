package com.mugsun.boot.common.crypto;

import java.util.Collection;

/**
 * 盲索引自动维护实体注册扩展点：各业务域通过本接口声明需要挂载 {@link BlindIndexEntityListener}
 * 的实体类，避免底层 {@code common} 包反向耦合高层业务实体。
 */
@FunctionalInterface
public interface BlindIndexEntityTypeProvider {

	/** 需要注册盲索引 Insert/Update 监听的实体类型列表 */
	Collection<Class<?>> entityTypes();
}
