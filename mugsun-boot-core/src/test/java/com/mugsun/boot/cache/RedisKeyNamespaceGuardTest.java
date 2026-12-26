package com.mugsun.boot.cache;

import com.mugsun.boot.job.CacheEvictProcessor;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.core.StringRedisTemplate;
import tech.powerjob.worker.core.processor.ProcessResult;
import tech.powerjob.worker.core.processor.TaskContext;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 守卫测试：扫描全仓所有 "mugsun:*" Redis 键前缀，防止新引入的凭据/令牌/验证码/限流/锁键
 * 因缓存管理页或定时清理任务使用黑名单而意外暴露。
 */
class RedisKeyNamespaceGuardTest {

	private static final Pattern MUGSUN_KEY_LITERAL = Pattern.compile("\"(mugsun:[a-z0-9:_-]+)\"");

	private static final List<String> SENSITIVE_MARKERS = List.of(
		"auth", "oauth", "2fa", "totp", "forget", "ws", "presigned", "captcha",
		"social", "login", "repeat", ":rl:", "throttle", "crypto", "pending-delete",
		"visual-token", "visual-draft", "track");

	@Test
	void noSensitiveRedisPrefixInRepoIsExposedByCacheController() throws Exception {
		Path bootRoot = Path.of("..").toAbsolutePath().normalize();
		List<String> leaked = new ArrayList<>();
		List<Path> srcRoots;
		try (Stream<Path> modules = Files.list(bootRoot)) {
			srcRoots = modules
				.filter(Files::isDirectory)
				.map(m -> m.resolve("src/main/java"))
				.filter(Files::isDirectory)
				.toList();
		}
		assertThat(srcRoots).isNotEmpty();
		for (Path srcRoot : srcRoots) {
			try (Stream<Path> walk = Files.walk(srcRoot)) {
				List<Path> javaFiles = walk
					.filter(Files::isRegularFile)
					.filter(p -> p.toString().endsWith(".java"))
					.toList();
				for (Path file : javaFiles) {
					String content = Files.readString(file);
					Matcher m = MUGSUN_KEY_LITERAL.matcher(content);
					while (m.find()) {
						String prefix = m.group(1);
						if ("mugsun:*".equals(prefix)) {
							continue;
						}
						String sampleKey = prefix.endsWith(":") ? prefix + "sample" : prefix;
						boolean looksSensitive = SENSITIVE_MARKERS.stream().anyMatch(prefix::contains);
						if (looksSensitive && CacheController.allowedKey(sampleKey)) {
							leaked.add(file.getFileName() + " -> " + prefix);
						}
					}
				}
			}
		}
		assertThat(leaked)
			.as("所有凭据/认证/验证码/锁/限流 Redis 键必须被 CacheController 白名单拒绝")
			.isEmpty();
	}

	@Test
	void cacheEvictProcessorRejectsCredentialAndNonAllowlistedGroups() {
		StringRedisTemplate redis = Mockito.mock(StringRedisTemplate.class);
		CacheEvictProcessor processor = new CacheEvictProcessor(redis);
		for (String forbidden : List.of("mugsun:auth", "mugsun:oauth", "mugsun:2fa", "mugsun:ws", "mugsun:login")) {
			TaskContext ctx = new TaskContext();
			ctx.setJobParams(forbidden);
			ProcessResult result = processor.process(ctx);
			assertThat(result.isSuccess()).as("group=%s 必须被拒绝", forbidden).isFalse();
		}
		verifyNoInteractions(redis);
	}
}
