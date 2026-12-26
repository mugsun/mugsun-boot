package com.mugsun.boot.tenant;

import com.mugsun.core.tool.context.TenantContextHolder;
import com.mugsun.core.tool.context.TenantContextProvider;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * 租户上下文桥接器：把 {@link TenantContext} 注册为 {@code mugsun-core} {@link TenantContextHolder}
 * 的底层 {@link TenantContextProvider}，确保 {@code mugsun-starter-tx} {@code OutboxTemplate} 落库时
 * 始终持久化当前有效 {@code tenantId}，且 {@code OutboxRelay} 投递时能精确切换并恢复线程租户上下文。
 */
@Component
public class MugsunTenantContextBridge implements TenantContextProvider {

	@PostConstruct
	public void register() {
		TenantContextHolder.setProvider(this);
	}

	@PreDestroy
	public void unregister() {
		if (TenantContextHolder.getProvider() == this) {
			TenantContextHolder.setProvider(null);
		}
	}

	@Override
	public Optional<String> currentTenantId() {
		String current = TenantContext.current();
		return (current == null || current.isBlank()) ? Optional.empty() : Optional.of(current);
	}

	@Override
	public <T> T execute(String tenantId, Supplier<T> action) {
		String prev = TenantContext.getRaw();
		if (tenantId == null || tenantId.isBlank()) {
			TenantContext.clear();
		} else {
			TenantContext.set(tenantId);
		}
		try {
			return action.get();
		} finally {
			if (prev == null) {
				TenantContext.clear();
			} else {
				TenantContext.set(prev);
			}
		}
	}
}
