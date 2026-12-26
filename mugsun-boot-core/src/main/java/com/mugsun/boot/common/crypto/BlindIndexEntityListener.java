package com.mugsun.boot.common.crypto;

import com.mugsun.boot.system.entity.SysUser;
import com.mybatisflex.annotation.InsertListener;
import com.mybatisflex.annotation.UpdateListener;
import com.mybatisflex.core.FlexGlobalConfig;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Component;

/**
 * 盲索引自动维护监听器：在标注了 {@link SearchableField} 的实体写入前自动计算并填充 HMAC-SM3
 * 精确哈希（{@code *_hash}）与 3-gram 模糊盲索引（{@code *_bidx}），消除手工维护漏写。
 */
@Component
public class BlindIndexEntityListener implements InsertListener, UpdateListener, SmartInitializingSingleton {

	private final BlindIndexService blindIndexService;

	public BlindIndexEntityListener(BlindIndexService blindIndexService) {
		this.blindIndexService = blindIndexService;
	}

	@Override
	public void afterSingletonsInstantiated() {
		FlexGlobalConfig config = FlexGlobalConfig.getDefaultConfig();
		config.registerInsertListener(this, SysUser.class);
		config.registerUpdateListener(this, SysUser.class);
	}

	@Override
	public void onInsert(Object entity) {
		blindIndexService.populateEntity(entity);
	}

	@Override
	public void onUpdate(Object entity) {
		blindIndexService.populateEntity(entity);
	}
}
