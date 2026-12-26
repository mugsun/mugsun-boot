package com.mugsun.boot.track;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 架构守卫：禁止任何标有 {@code @TrackDS} 的服务类直接调用 {@code StpUtil}，
 * 避免埋点数据源切面与主库/Sa-Token 会话读取混杂产生连接与分层污染。
 */
class TrackDsArchGuardTest {

	@Test
	void trackDsServicesMustNotReferenceStpUtil() throws IOException {
		Path src = Path.of("src/main/java");
		if (!Files.isDirectory(src)) {
			src = Path.of("mugsun-boot-track/src/main/java");
		}
		List<String> violations = new ArrayList<>();
		try (Stream<Path> walk = Files.walk(src)) {
			for (Path p : walk.filter(f -> f.toString().endsWith(".java")).sorted().toList()) {
				String text = Files.readString(p);
				boolean annotatedTrackDs = text.lines().anyMatch(l -> l.trim().startsWith("@TrackDS"));
				if (annotatedTrackDs && text.contains("StpUtil")) {
					violations.add(src.relativize(p).toString());
				}
			}
		}
		assertThat(violations)
			.as("@TrackDS 服务严禁调用 StpUtil，登录态/用户 ID 必须在 Controller 层解析后传入")
			.isEmpty();
	}
}
