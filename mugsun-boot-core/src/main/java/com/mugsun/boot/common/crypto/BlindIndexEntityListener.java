package com.mugsun.boot.common.crypto;

import com.mybatisflex.annotation.InsertListener;
import com.mybatisflex.annotation.UpdateListener;
import com.mybatisflex.core.FlexGlobalConfig;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 盲索引自动维护监听器：在标注了 {@link SearchableField} 的实体写入前自动计算并填充 HMAC-SM3
 * 精确哈希（{@code *_hash}）与 3-gram 模糊盲索引（{@code *_bidx}），消除手工维护漏写。
 */
@Component
public class BlindIndexEntityListener implements InsertListener, UpdateListener, SmartInitializingSingleton {

	private final BlindIndexService blindIndexService;
	private final List<BlindIndexEntityTypeProvider> entityTypeProviders;

	@Autowired
	public BlindIndexEntityListener(BlindIndexService blindIndexService,
									ObjectProvider<BlindIndexEntityTypeProvider> providers) {
		this.blindIndexService = blindIndexService;
		this.entityTypeProviders = providers == null ? List.of() : providers.orderedStream().toList();
	}

	public BlindIndexEntityListener(BlindIndexService blindIndexService) {
		this.blindIndexService = blindIndexService;
		this.entityTypeProviders = List.of();
	}

	@Override
	public void afterSingletonsInstantiated() {
		Set<Class<?>> targets = new LinkedHashSet<>();
		for (BlindIndexEntityTypeProvider provider : entityTypeProviders) {
			Collection<Class<?>> provided = provider.entityTypes();
			if (provided != null) {
				targets.addAll(provided);
			}
		}
		if (targets.isEmpty()) {
			return;
		}
		FlexGlobalConfig config = FlexGlobalConfig.getDefaultConfig();
		for (Class<?> entityType : targets) {
			config.registerInsertListener(this, entityType);
			config.registerUpdateListener(this, entityType);
		}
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
