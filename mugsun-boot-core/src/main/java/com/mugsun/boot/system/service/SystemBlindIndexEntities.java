package com.mugsun.boot.system.service;

import com.mugsun.boot.common.crypto.BlindIndexEntityTypeProvider;
import com.mugsun.boot.system.entity.SysUser;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;

/**
 * 系统域盲索引受管实体注册（解耦 {@code common.crypto} 对 {@code SysUser} 的反向依赖）。
 */
@Component
public class SystemBlindIndexEntities implements BlindIndexEntityTypeProvider {

	@Override
	public Collection<Class<?>> entityTypes() {
		return List.of(SysUser.class);
	}
}
