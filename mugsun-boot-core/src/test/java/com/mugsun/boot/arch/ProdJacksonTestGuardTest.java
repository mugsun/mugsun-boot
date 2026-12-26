package com.mugsun.boot.arch;

import tools.jackson.databind.json.JsonMapper;
import com.mugsun.boot.support.TestJson;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 架构守卫：认证（auth）、WebSocket（websocket）、租户（tenant）、开放平台（oauth）与安全（security）核心包的单元测试
 * 禁止裸 {@code new ObjectMapper(...)} / {@code JsonMapper.builder()}，必须使用 {@link TestJson#prodObjectMapper()}
 * （直接复用生产 {@code SafeNumberModule} 与 Spring Boot 默认配置）。
 */
class ProdJacksonTestGuardTest {

	private static final List<String> GUARDED_PACKAGES = List.of(
		"mugsun-boot-core/src/test/java/com/mugsun/boot/auth",
		"mugsun-boot-core/src/test/java/com/mugsun/boot/websocket",
		"mugsun-boot-core/src/test/java/com/mugsun/boot/tenant",
		"mugsun-boot-core/src/test/java/com/mugsun/boot/oauth",
		"mugsun-boot-core/src/test/java/com/mugsun/boot/security"
	);

	private static final Pattern RAW_OBJECT_MAPPER = Pattern.compile(
		"\\bnew\\s+(?:(?:com\\.fasterxml|tools)\\.jackson\\.databind\\.(?:json\\.)?)?(?:ObjectMapper|JsonMapper)\\s*\\(|\\bJsonMapper\\s*\\.\\s*(?:builder|shared)\\s*\\(");

	@Test
	@DisplayName("auth / websocket / tenant / oauth / security 测试禁止裸 ObjectMapper，必须使用 TestJson.prodObjectMapper()")
	void criticalSecurityTestsMustUseProdObjectMapper() throws IOException {
		List<String> violations = scan(repoRoot());
		assertThat(violations)
			.as("发现裸 ObjectMapper/JsonMapper，会导致单测与生产 SafeNumberModule/Jackson 行为脱节。请改用 TestJson.prodObjectMapper()")
			.isEmpty();
	}

	@Test
	@DisplayName("TestJson.prodJsonMapper 与生产 SafeNumberModule 同构：小 Long 保持数字、雪花大 Long 转字符串、容忍未知字段")
	void prodObjectMapperMatchesSafeNumberModuleParity() throws Exception {
		JsonMapper om = TestJson.prodJsonMapper();
		Map<String, Object> payload = new LinkedHashMap<>();
		payload.put("smallId", 42L);
		payload.put("snowflakeId", 117511537009000132L);
		String json = om.writeValueAsString(payload);

		assertThat(json).contains("\"smallId\":42");
		assertThat(json).contains("\"snowflakeId\":\"117511537009000132\"");
		SampleDto dto = om.readValue("{\"name\":\"ok\",\"extraField\":123}", SampleDto.class);
		assertThat(dto.name()).isEqualTo("ok");
	}

	@Test
	@DisplayName("反证夹具：在受护测试包里裸写 new ObjectMapper() 或 JsonMapper.builder() 会被守卫直接拦下")
	void guardRejectsRawObjectMapperInProtectedPackages(@TempDir Path tmp) throws IOException {
		Path fake1 = tmp.resolve("mugsun-boot-core/src/test/java/com/mugsun/boot/auth/FakeTokenTest.java");
		Path fake2 = tmp.resolve("mugsun-boot-core/src/test/java/com/mugsun/boot/security/FakeSecTest.java");
		Files.createDirectories(fake1.getParent());
		Files.createDirectories(fake2.getParent());
		Files.writeString(fake1, "package com.mugsun.boot.auth; class FakeTokenTest { Object m = new ObjectMapper(); }",
			StandardCharsets.UTF_8);
		Files.writeString(fake2, "package com.mugsun.boot.security; class FakeSecTest { Object m = JsonMapper.builder().build(); }",
			StandardCharsets.UTF_8);

		List<String> violations = scan(tmp);
		assertThat(violations).hasSize(2);
		assertThat(violations.get(0)).contains("FakeTokenTest.java");
		assertThat(violations.get(1)).contains("FakeSecTest.java");
	}

	record SampleDto(String name) {
	}

	static List<String> scan(Path root) throws IOException {
		List<String> violations = new ArrayList<>();
		for (String relDir : GUARDED_PACKAGES) {
			Path dir = root.resolve(relDir);
			if (!Files.isDirectory(dir)) {
				continue;
			}
			List<Path> files;
			try (Stream<Path> s = Files.walk(dir)) {
				files = s.filter(p -> p.toString().endsWith(".java")).sorted().toList();
			}
			for (Path f : files) {
				String code = stripComments(Files.readString(f, StandardCharsets.UTF_8));
				if (RAW_OBJECT_MAPPER.matcher(code).find()) {
					violations.add(root.relativize(f).toString().replace('\\', '/')
						+ " : 禁止裸 ObjectMapper/JsonMapper，请改用 TestJson.prodObjectMapper()");
				}
			}
		}
		return violations;
	}

	private static final Pattern COMMENT_OR_STRING = Pattern.compile(
		"\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|/\\*.*?\\*/|//[^\\r\\n]*", Pattern.DOTALL);

	private static String stripComments(String src) {
		return COMMENT_OR_STRING.matcher(src).replaceAll(m -> {
			String g = m.group();
			return (g.startsWith("\"") || g.startsWith("'")) ? java.util.regex.Matcher.quoteReplacement(g) : " ";
		});
	}

	private static Path repoRoot() {
		Path cur = Path.of("").toAbsolutePath().normalize();
		if (Files.exists(cur.resolve("pom.xml")) && Files.isDirectory(cur.resolve("mugsun-boot-core"))) {
			return cur;
		}
		Path parent = cur.getParent();
		assertThat(parent).isNotNull();
		assertThat(parent.resolve("pom.xml")).as("从 mugsun-boot-core 往上一级应是仓库根").exists();
		return parent;
	}
}
