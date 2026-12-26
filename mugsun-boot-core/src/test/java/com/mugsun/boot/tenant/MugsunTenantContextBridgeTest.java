package com.mugsun.boot.tenant;

import com.mugsun.core.tool.context.TenantContextHolder;
import com.mugsun.core.tool.context.TenantContextProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 租户上下文桥接回归守卫：验证 {@link MugsunTenantContextBridge} 将 {@link TenantContext} 桥接到
 * {@code mugsun-core} {@link TenantContextHolder}，确保 {@code OutboxTemplate} 落库读取真实活跃租户
 * 且 {@code OutboxRelay} 投递时恢复并清理线程租户上下文。
 */
class MugsunTenantContextBridgeTest {

	private final TenantContextProvider previousProvider = TenantContextHolder.getProvider();

	@AfterEach
	void tearDown() {
		TenantContext.clear();
		TenantContextHolder.clear();
		TenantContextHolder.setProvider(previousProvider);
	}

	@Test
	@DisplayName("注册桥接前 TenantContextHolder 读不到 TenantContext；注册后实时读取真实活跃租户")
	void bridgesTenantContextToCoreHolder() {
		TenantContextHolder.setProvider(null);
		Optional<String> unbridged = TenantContext.execute("100001", TenantContextHolder::currentTenantId);
		assertThat(unbridged).as("未桥接时 core Holder 丢失租户").isEmpty();

		MugsunTenantContextBridge bridge = new MugsunTenantContextBridge();
		bridge.register();
		try {
			assertThat(TenantContext.execute("100001", TenantContextHolder::currentTenantId))
				.contains("100001");
			assertThat(TenantContext.ignore(TenantContextHolder::currentTenantId))
				.as("显式忽略作用域返回 empty 而非哨兵串")
				.isEmpty();
			assertThat(TenantContext.execute(TenantContext.ALL, TenantContextHolder::currentTenantId))
				.as("ALL 哨兵视图返回 empty")
				.isEmpty();
			assertThat(TenantContextHolder.currentTenantId()).isEmpty();
		} finally {
			bridge.unregister();
		}
		assertThat(TenantContextHolder.getProvider()).isNull();
	}

	@Test
	@DisplayName("OutboxRelay 经 TenantContextHolder.run 切换租户并严格在 finally 恢复外层/清空线程变量")
	void holderExecuteSwitchesAndRestoresTenantEvenOnException() {
		MugsunTenantContextBridge bridge = new MugsunTenantContextBridge();
		bridge.register();
		try {
			AtomicReference<String> seenInside = new AtomicReference<>();
			TenantContext.execute("100001", () -> {
				TenantContextHolder.run("200002", () -> {
					seenInside.set(TenantContext.current());
					assertThat(TenantContextHolder.currentTenantId()).contains("200002");
				});
				assertThat(TenantContext.current()).as("退出后精确恢复外层租户").isEqualTo("100001");

				// 空白/null 租户事件：执行期内清空当前租户，退出后恢复外层
				TenantContextHolder.run("  ", () -> assertThat(TenantContext.current()).isNull());
				assertThat(TenantContext.current()).isEqualTo("100001");
			});
			assertThat(seenInside.get()).isEqualTo("200002");
			assertThat(TenantContext.getRaw()).isNull();

			// 异常场景同样清理，零线程复用污染
			assertThatThrownBy(() -> TenantContextHolder.run("300003", () -> {
				assertThat(TenantContext.current()).isEqualTo("300003");
				throw new IllegalStateException("relay failure");
			})).isInstanceOf(IllegalStateException.class);
			assertThat(TenantContext.getRaw()).isNull();
			assertThat(TenantContextHolder.currentTenantId()).isEmpty();
		} finally {
			bridge.unregister();
		}
	}
}
