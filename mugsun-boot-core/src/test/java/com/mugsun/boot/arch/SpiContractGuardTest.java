package com.mugsun.boot.arch;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 架构守卫：锁定全仓 {@code * /spi/*} 端口边界与云同步接缝：
 * <ol>
 *   <li>所有 {@code spi} 包仅允许声明端口接口、不可变 record/DTO 或枚举，严禁依赖 {@code mapper.*}、{@code controller.*}、
 *       {@code entity.*}、MyBatis-Flex {@code BaseMapper} 或 Spring MVC {@code @RestController}/{@code @Service}；</li>
 *   <li>后台处理器（{@code *Processor.java}）不得反向依赖 {@code *Controller}（保持任务层与 Web 控制层单向解耦，
 *       如 {@code CacheEvictProcessor} 必须依赖 {@code CacheKeyWhitelist} 而非 {@code CacheController}）。</li>
 * </ol>
 */
class SpiContractGuardTest {

	private static final List<String> MODULES = List.of(
		"mugsun-boot-core", "mugsun-boot-gis", "mugsun-boot-track", "mugsun-boot-ai");

	private static final Pattern FORBIDDEN_SPI_IMPORT = Pattern.compile(
		"import\\s+(?:com\\.mugsun\\.boot\\.[a-z0-9_.]+\\.(?:mapper|controller|entity)\\.|"
			+ "com\\.mybatisflex\\.|org\\.springframework\\.web\\.bind\\.annotation\\.|"
			+ "org\\.springframework\\.stereotype\\.(?:Service|Component|Controller|Repository))");

	private static final Pattern FORBIDDEN_SPI_ANNOTATION = Pattern.compile(
		"@(?:RestController|Controller|Service|Component|Repository|Table)\\b");

	private static final Pattern CONTROLLER_IMPORT = Pattern.compile(
		"import\\s+com\\.mugsun\\.boot\\.[a-z0-9_.]+\\.controller\\.\\w+Controller;");

	@Test
	@DisplayName("全仓 */spi/* 端口严格保持纯契约边界，不耦合 Mapper/Entity/Controller/ORM")
	void allSpiContractsStayPureAndDecoupled() throws IOException {
		Path root = repoRoot();
		int[] spiCount = {0};
		List<String> violations = scanSpiContracts(root, spiCount);
		assertThat(spiCount[0]).as("应至少扫描到 20 个 SPI 端口文件").isGreaterThanOrEqualTo(20);
		assertThat(violations)
			.as("SPI 端口边界违规（SPI 只能暴露纯接口与不可变 DTO，不得依赖 Mapper/Entity/Controller/MyBatis-Flex）")
			.isEmpty();
	}

	@Test
	@DisplayName("后台任务 Processor 不得反向依赖 Controller（保持任务层与 Web 层模块边界解耦）")
	void processorsNeverDependOnControllers() throws IOException {
		List<String> violations = scanProcessorControllerLeaks(repoRoot());
		assertThat(violations)
			.as("发现 Processor 反向耦合 Controller，请抽离非 Controller 的共享类（参考 CacheKeyWhitelist）")
			.isEmpty();
	}

	@Test
	@DisplayName("跨服务解耦边界：DataRecordEntityListener 不硬导入业务实体，McpAuthFilter 与 SecurityComplianceService 仅走 SPI")
	void crossServiceSeamsStayDecoupled() throws IOException {
		Path root = repoRoot();
		String listener = Files.readString(
			root.resolve("mugsun-boot-core/src/main/java/com/mugsun/boot/log/DataRecordEntityListener.java"),
			StandardCharsets.UTF_8);
		assertThat(listener).doesNotContain("import com.mugsun.boot.system.entity.");

		String mcpFilter = Files.readString(
			root.resolve("mugsun-boot-ai/src/main/java/com/mugsun/boot/ai/mcp/McpAuthFilter.java"),
			StandardCharsets.UTF_8);
		assertThat(mcpFilter).doesNotContain("import com.mugsun.boot.oauth.OAuthService;");

		String compliance = Files.readString(
			root.resolve("mugsun-boot-core/src/main/java/com/mugsun/boot/security/SecurityComplianceService.java"),
			StandardCharsets.UTF_8);
		assertThat(compliance)
			.doesNotContain("import com.mugsun.boot.auth.TotpService;")
			.doesNotContain("import com.mugsun.boot.log.OperationLogService;");
	}

	@Test
	@DisplayName("反证夹具：SPI 违规引入 Mapper 或 Processor 反向依赖 Controller 均会被守卫立即拦下")
	void guardRejectsSpiLeakAndProcessorControllerCoupling(@TempDir Path tmp) throws IOException {
		Path badSpi = tmp.resolve("mugsun-boot-core/src/main/java/com/mugsun/boot/demo/spi/BadPort.java");
		Files.createDirectories(badSpi.getParent());
		Files.writeString(badSpi, """
			package com.mugsun.boot.demo.spi;
			import com.mugsun.boot.system.mapper.SysUserMapper;
			public interface BadPort {}
			""", StandardCharsets.UTF_8);

		Path badProc = tmp.resolve("mugsun-boot-core/src/main/java/com/mugsun/boot/job/BadProcessor.java");
		Files.createDirectories(badProc.getParent());
		Files.writeString(badProc, """
			package com.mugsun.boot.job;
			import com.mugsun.boot.cache.controller.CacheController;
			public class BadProcessor {}
			""", StandardCharsets.UTF_8);

		assertThat(scanSpiContracts(tmp, new int[1])).hasSize(1);
		assertThat(scanProcessorControllerLeaks(tmp)).hasSize(1);
	}

	static List<String> scanSpiContracts(Path root, int[] spiCount) throws IOException {
		List<String> violations = new ArrayList<>();
		for (String module : MODULES) {
			Path src = root.resolve(module).resolve("src/main/java");
			if (!Files.isDirectory(src)) {
				continue;
			}
			List<Path> spiFiles;
			try (Stream<Path> s = Files.walk(src)) {
				spiFiles = s.filter(Files::isRegularFile)
					.filter(p -> p.toString().endsWith(".java"))
					.filter(p -> p.toString().replace('\\', '/').contains("/spi/"))
					.sorted().toList();
			}
			spiCount[0] += spiFiles.size();
			for (Path file : spiFiles) {
				String code = Files.readString(file, StandardCharsets.UTF_8);
				String rel = root.relativize(file).toString().replace('\\', '/');
				if (FORBIDDEN_SPI_IMPORT.matcher(code).find()) {
					violations.add(rel + " : SPI 禁止引入 mapper/entity/controller/MyBatis-Flex/Spring MVC 依赖");
				}
				if (FORBIDDEN_SPI_ANNOTATION.matcher(code).find()) {
					violations.add(rel + " : SPI 禁止标注 @RestController/@Service/@Component/@Table");
				}
			}
		}
		return violations;
	}

	static List<String> scanProcessorControllerLeaks(Path root) throws IOException {
		List<String> violations = new ArrayList<>();
		for (String module : MODULES) {
			Path src = root.resolve(module).resolve("src/main/java");
			if (!Files.isDirectory(src)) {
				continue;
			}
			List<Path> processors;
			try (Stream<Path> s = Files.walk(src)) {
				processors = s.filter(Files::isRegularFile)
					.filter(p -> p.getFileName().toString().endsWith("Processor.java"))
					.sorted().toList();
			}
			for (Path file : processors) {
				String code = Files.readString(file, StandardCharsets.UTF_8);
				if (CONTROLLER_IMPORT.matcher(code).find()) {
					violations.add(root.relativize(file).toString().replace('\\', '/')
						+ " : Processor 不得直接依赖 Controller");
				}
			}
		}
		return violations;
	}

	private static Path repoRoot() {
		Path cur = Path.of("").toAbsolutePath().normalize();
		if (Files.exists(cur.resolve("pom.xml")) && Files.isDirectory(cur.resolve("mugsun-boot-core"))) {
			return cur;
		}
		Path parent = cur.getParent();
		assertThat(parent).isNotNull();
		assertThat(parent.resolve("pom.xml")).exists();
		return parent;
	}
}
