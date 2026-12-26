package com.mugsun.boot;

import com.mugsun.boot.arch.SpringComponentConstructorGuardTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 全量装配反射守卫：在 {@code mugsun-boot-server}（同时装载 core / gis / track / ai 全部模块）上
 * 反射扫描 {@code com.mugsun.boot} 全部 Spring 构造型类，确保任意多构造器 Bean 均具备无参构造或 {@code @Autowired}/{@code @Inject}。
 */
class SpringComponentConstructorAllModulesGuardTest {

	@Test
	@DisplayName("全模块（core/gis/track/ai）反射扫描：所有 Spring Bean 构造器均可被 Spring 唯一定位")
	void allFourModulesReflectivelyHaveUnambiguousSpringConstructors() {
		SpringComponentConstructorGuardTest.ScanResult result =
			SpringComponentConstructorGuardTest.scanClasspathBeans(
				"com.mugsun.boot", Thread.currentThread().getContextClassLoader());

		List<String> scanned = result.scannedBeans();
		assertThat(scanned).anyMatch(c -> c.startsWith("com.mugsun.boot.system."));
		assertThat(scanned).anyMatch(c -> c.startsWith("com.mugsun.boot.gis."));
		assertThat(scanned).anyMatch(c -> c.startsWith("com.mugsun.boot.track."));
		assertThat(scanned).anyMatch(c -> c.startsWith("com.mugsun.boot.ai."));
		assertThat(result.violations())
			.as("全模块反射扫描发现 Spring Bean 多构造函数歧义，请给 Spring 主构造器补加 @Autowired")
			.isEmpty();
	}
}
