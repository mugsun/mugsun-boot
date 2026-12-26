package com.mugsun.boot.job;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import tech.powerjob.worker.core.processor.ProcessResult;
import tech.powerjob.worker.core.processor.TaskContext;
import tech.powerjob.worker.log.OmsLogger;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link CacheEvictProcessor} 白名单边界与解耦守卫测试。
 */
class CacheEvictProcessorTest {

	@Test
	@DisplayName("非白名单或空分组直接拒绝且不访问 Redis")
	void rejectsDisallowedGroupsWithoutTouchingRedis() {
		StringRedisTemplate redis = Mockito.mock(StringRedisTemplate.class);
		CacheEvictProcessor processor = new CacheEvictProcessor(redis);

		for (String bad : List.of("", "   ", "mugsun:*", "mugsun:auth", "mugsun:oauth", "mugsun:track")) {
			TaskContext ctx = new TaskContext();
			ctx.setJobParams(bad);
			ProcessResult result = processor.process(ctx);
			assertThat(result.isSuccess()).as("group=%s 应拒绝", bad).isFalse();
		}
		verifyNoInteractions(redis);
	}

	@Test
	@DisplayName("白名单分组正常扫描并批量清理命中键")
	@SuppressWarnings("unchecked")
	void evictsKeysForAllowlistedGroup() {
		StringRedisTemplate redis = Mockito.mock(StringRedisTemplate.class);
		Cursor<String> cursor = Mockito.mock(Cursor.class);
		Mockito.doAnswer(inv -> {
			java.util.function.Consumer<String> consumer = inv.getArgument(0);
			consumer.accept("mugsun:dict:status");
			consumer.accept("mugsun:dict:gender");
			return null;
		}).when(cursor).forEachRemaining(any());
		when(redis.scan(any(ScanOptions.class))).thenReturn(cursor);

		TaskContext ctx = new TaskContext();
		ctx.setJobParams("mugsun:dict");
		ctx.setOmsLogger(Mockito.mock(OmsLogger.class));

		ProcessResult result = new CacheEvictProcessor(redis).process(ctx);
		assertThat(result.isSuccess()).isTrue();
		assertThat(result.getMsg()).contains("2");
		verify(redis).delete(List.of("mugsun:dict:status", "mugsun:dict:gender"));
	}

	@Test
	@DisplayName("CacheEvictProcessor 不得反向依赖 CacheController（保持任务处理器与 Web 控制层解耦）")
	void doesNotDependOnCacheController() throws Exception {
		Path source = Path.of("src/main/java/com/mugsun/boot/job/CacheEvictProcessor.java");
		String text = Files.readString(source);
		assertThat(text).doesNotContain("CacheController");
		assertThat(text).contains("CacheKeyWhitelist");
	}
}
