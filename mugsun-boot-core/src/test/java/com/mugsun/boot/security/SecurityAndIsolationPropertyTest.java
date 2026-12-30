package com.mugsun.boot.security;

import cn.dev33.satoken.session.SaSession;
import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.common.constant.TenantConstants;
import com.mugsun.boot.common.web.PageBounds;
import com.mugsun.boot.datasource.ReadReplicaSpiConfiguration;
import com.mugsun.boot.datasource.TenantDataSourceRegistry;
import com.mugsun.boot.support.TestJson;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.boot.tenant.TenantGuardInterceptor;
import com.mugsun.boot.tenant.TenantValidator;
import com.mugsun.boot.tenant.spi.TenantLookupPort;
import com.mugsun.boot.tenant.spi.TenantSnapshot;
import com.mugsun.core.datasource.ReadOnlyContext;
import com.mugsun.core.datasource.ReadOnlyReplicaAspect;
import com.mugsun.core.datasource.ReadReplicaProperties;
import com.mugsun.core.datasource.TenantDataSourceResolver;
import com.mugsun.core.lock.template.LockTemplate;
import com.mugsun.core.tool.exception.ForbiddenException;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.datasource.DataSourceKey;
import com.mybatisflex.core.datasource.FlexDataSource;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.LongRange;
import net.jqwik.api.constraints.StringLength;
import org.mockito.MockedStatic;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * 安全与多租户隔离核心属性测试（jqwik PBT）：
 * 覆盖出站 SSRF 绕过模糊测试、@ReadOnly + @TenantRouted 并发线程隔离、
 * TenantGuardInterceptor fail-closed 模糊测试、SafeNumber 与 SQL LIKE 转义不变量。
 * 遵循 ProdJacksonTestGuardTest 约定，统一使用 {@link TestJson#prodJsonMapper()}。
 */
class SecurityAndIsolationPropertyTest {

	private static final long JS_MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
	private static final ObjectMapper PROD_MAPPER = TestJson.prodJsonMapper();

	@Property(tries = 600)
	void outboundUrlValidatorBlocksPrivateLoopbackMetadataAndNonHttpSchemes(
			@ForAll("adversarialPrivateOrMetadataIps") byte[] addrBytes,
			@ForAll boolean putInAllowlist,
			@ForAll @IntRange(min = 1, max = 65535) int port) throws Exception {
		InetAddress resolved = InetAddress.getByAddress(addrBytes);
		String host = "ssrf-target.example.com";
		List<String> allow = putInAllowlist ? List.of(host, "*.example.com") : List.of();
		String url = "http://" + host + ":" + port + "/probe";

		boolean isMetadata = (addrBytes.length == 4
			&& ((addrBytes[0] & 0xff) == 169 && (addrBytes[1] & 0xff) == 254
				|| ((addrBytes[0] & 0xff) == 100 && (addrBytes[1] & 0xff) == 100
					&& (addrBytes[2] & 0xff) == 100 && (addrBytes[3] & 0xff) == 200)))
			|| (addrBytes.length == 16 && (addrBytes[0] & 0xff) == 0xfd && (addrBytes[1] & 0xff) == 0x00);

		if (isMetadata || !putInAllowlist) {
			assertThatThrownBy(() -> OutboundUrlValidator.resolveSafe(url, allow, h -> new InetAddress[]{resolved}))
				.as("ip=%s allow=%s 必须拒绝", resolved.getHostAddress(), putInAllowlist)
				.isInstanceOf(ServiceException.class);
		} else {
			OutboundUrlValidator.ResolvedEndpoint ep =
				OutboundUrlValidator.resolveSafe(url, allow, h -> new InetAddress[]{resolved});
			assertThat(ep.primaryAddress()).isEqualTo(resolved);
			assertThat(ep.port()).isEqualTo(port);
		}
	}

	@Property(tries = 500)
	void outboundUrlValidatorBlocksDecimalHexOctalRepresentationsAndDangerousSchemes(
			@ForAll("dangerousSchemes") String scheme,
			@ForAll("adversarialEncodedHosts") String encodedHost,
			@ForAll("cloudMetadataHosts") String metadataHost) {
		assertThatThrownBy(() -> OutboundUrlValidator.resolveSafe(scheme + "://example.com/x", List.of(),
			h -> new InetAddress[]{InetAddress.getByName("8.8.8.8")}))
			.isInstanceOf(ServiceException.class);

		// 默认空白名单下：十进制/十六进制/八进制/IPv6-mapped 回环与元数据伪装一律拒绝
		assertThatThrownBy(() -> OutboundUrlValidator.resolveSafe(
			"http://" + encodedHost + "/latest/meta-data/",
			List.of(),
			h -> new InetAddress[]{InetAddress.getByAddress(new byte[]{127, 0, 0, 1})}))
			.as("空白名单下 encodedHost=%s 必须被拒", encodedHost)
			.isInstanceOf(ServiceException.class);

		// 即使显式放入 allowHosts 白名单，云元数据地址仍必须无条件阻断
		assertThatThrownBy(() -> OutboundUrlValidator.resolveSafe(
			"http://" + metadataHost + "/latest/meta-data/",
			List.of(metadataHost),
			h -> new InetAddress[]{InetAddress.getByAddress(new byte[]{(byte) 169, (byte) 254, (byte) 169, (byte) 254})}))
			.as("白名单内 metadataHost=%s 仍必须无条件阻断", metadataHost)
			.isInstanceOf(ServiceException.class);
	}

	@Property(tries = 500)
	void readOnlyReplicaNeverHijacksTenantRoutedOrDedicatedDataSourceAcrossThreads(
			@ForAll("tenantCodes") String tenantA,
			@ForAll("tenantCodes") String tenantB,
			@ForAll boolean dedicatedA,
			@ForAll boolean forcePrimaryA) throws Exception {
		java.util.Map<String, DataSource> dsMap = new java.util.LinkedHashMap<>();
		dsMap.put(TenantDataSourceRegistry.DEFAULT_KEY, mock(DataSource.class));
		dsMap.put("replica1", mock(DataSource.class));
		FlexDataSource flex = mock(FlexDataSource.class);
		when(flex.getDataSourceMap()).thenReturn(dsMap);

		ReadReplicaProperties props = new ReadReplicaProperties();
		props.setEnabled(true);
		props.setKeys(List.of("replica1"));
		props.setHonorTenantRoute(true);

		TenantDataSourceRegistry registry = mock(TenantDataSourceRegistry.class);
		when(registry.resolveDsKey(tenantA))
			.thenReturn(dedicatedA ? "tenant_" + tenantA : TenantDataSourceRegistry.DEFAULT_KEY);
		if (!tenantB.equals(tenantA)) {
			when(registry.resolveDsKey(tenantB)).thenReturn(TenantDataSourceRegistry.DEFAULT_KEY);
		}

		ReadOnlyReplicaAspect aspect = instantiateAspect(flex, props, registry);
		Method selectReplicaKey = ReadOnlyReplicaAspect.class.getDeclaredMethod("selectReplicaKey", String.class);
		selectReplicaKey.setAccessible(true);

		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			Callable<String> taskA = () -> TenantContext.execute(tenantA, () -> {
				if (forcePrimaryA) {
					return ReadOnlyContext.forcePrimary(() -> invokeSelect(selectReplicaKey, aspect, ""));
				}
				return invokeSelect(selectReplicaKey, aspect, "");
			});
			Callable<String> taskB = () -> TenantContext.execute(tenantB, () -> {
				DataSourceKey.use("track");
				try {
					return invokeSelect(selectReplicaKey, aspect, "");
				} finally {
					DataSourceKey.clear();
				}
			});
			List<Future<String>> results = pool.invokeAll(List.of(taskA, taskB));
			String chosenA = results.get(0).get();
			String chosenB = results.get(1).get();

			if (dedicatedA || forcePrimaryA) {
				assertThat(chosenA).as("独立租户库或 forcePrimary 绝不得路由到主库只读副本").isNull();
			} else {
				assertThat(chosenA).isEqualTo("replica1");
			}
			assertThat(chosenB).as("外层已压栈非 primary 源（track）绝不得被 @ReadOnly 劫持").isNull();
		} finally {
			pool.shutdownNow();
			TenantContext.clear();
			while (DataSourceKey.get() != null) {
				DataSourceKey.clear();
			}
		}
	}

	@Property(tries = 500)
	void tenantGuardInterceptorAlwaysFailsClosedOnMissingTenantCrossTenantHeaderOrUnentitledPackage(
			@ForAll("gatedSystemPaths") String path,
			@ForAll("tenantCodes") String sessionTenant,
			@ForAll("tenantCodes") String spoofedHeaderTenant,
			@ForAll @IntRange(min = 0, max = 2) int failureMode) {
		TenantLookupPort lookup = mock(TenantLookupPort.class);
		when(lookup.findByCode(sessionTenant))
			.thenReturn(new TenantSnapshot(sessionTenant, "T", 1, null, 900L, 10, 0, null));
		when(lookup.findPackageMenuKeys(900L)).thenReturn(Set.of("NonExistentRouteOnly"));

		TenantValidator validator = new TenantValidator(lookup, mock(LockTemplate.class));
		TenantGuardInterceptor interceptor = new TenantGuardInterceptor(validator);

		SaSession session = mock(SaSession.class);
		Object storedTenant = (failureMode == 0) ? (path.hashCode() % 2 == 0 ? null : "   ") : sessionTenant;
		when(session.get(TenantContext.TENANT_SESSION_KEY)).thenReturn(storedTenant);

		MockHttpServletRequest req = new MockHttpServletRequest("GET", path);
		if (failureMode == 1) {
			String foreign = spoofedHeaderTenant.equals(sessionTenant) ? "999999" : spoofedHeaderTenant;
			req.addHeader(TenantConstants.TENANT_HEADER, foreign);
		}

		try (MockedStatic<StpUtil> stp = mockStatic(StpUtil.class)) {
			stp.when(StpUtil::isLogin).thenReturn(true);
			stp.when(StpUtil::getSession).thenReturn(session);
			stp.when(StpUtil::getRoleList).thenReturn(List.of("admin"));

			assertThatThrownBy(() -> interceptor.preHandle(req, new MockHttpServletResponse(), new Object()))
				.as("mode=%d path=%s 必须 fail-closed 拒绝", failureMode, path)
				.isInstanceOf(ForbiddenException.class);
		}
	}

	@Property(tries = 1000)
	void safeNumberAndSqlLikeEscapePreserveExactInvariants(
			@ForAll long number,
			@ForAll @StringLength(min = 0, max = 80) String rawLike,
			@ForAll @LongRange(min = -10_000, max = 10_000) long pageNum,
			@ForAll @LongRange(min = -10_000, max = 10_000) long pageSize,
			@ForAll @LongRange(min = -100, max = 1_000) long maxPageSize) throws Exception {
		// 1) PageBounds 边界不变量
		assertThat(PageBounds.num(pageNum)).isGreaterThanOrEqualTo(1L);
		long boundedSize = PageBounds.size(pageSize, maxPageSize);
		assertThat(boundedSize).isBetween(1L, Math.max(maxPageSize, 1L));

		// 2) SQL LIKE 转义不变量：零未转义 % / _ 且反转义精确还原原文
		String escaped = PageBounds.escapeLike(rawLike);
		StringBuilder restored = new StringBuilder();
		for (int i = 0; i < escaped.length(); i++) {
			char c = escaped.charAt(i);
			if (c == '\\') {
				assertThat(i + 1).as("反斜杠不得悬空在末尾").isLessThan(escaped.length());
				char next = escaped.charAt(++i);
				assertThat(next).isIn('\\', '%', '_');
				restored.append(next);
			} else {
				assertThat(c).as("不允许存在未转义通配符").isNotIn('%', '_');
				restored.append(c);
			}
		}
		assertThat(restored.toString()).isEqualTo(rawLike);

		// 3) SafeNumberModule 不变量：|v| > 2^53-1 序列化为 String 防 JS 精度丢失，且反序列化无损还原
		String json = PROD_MAPPER.writeValueAsString(Map.of("id", number));
		JsonNode node = PROD_MAPPER.readTree(json).get("id");
		boolean exceedsJsSafe = Math.abs(number) > JS_MAX_SAFE_INTEGER || number == Long.MIN_VALUE;
		if (exceedsJsSafe) {
			assertThat(node.isString()).as("超 2^53-1 必须序列化为字符串: %s", number).isTrue();
			assertThat(Long.parseLong(node.asText())).isEqualTo(number);
		} else {
			assertThat(node.isIntegralNumber()).as("安全整数区间保持数值类型: %s", number).isTrue();
			assertThat(node.longValue()).isEqualTo(number);
		}
	}

	@Provide
	Arbitrary<byte[]> adversarialPrivateOrMetadataIps() {
		Arbitrary<byte[]> loopback = Arbitraries.bytes().array(byte[].class).ofSize(3)
			.map(b -> new byte[]{127, b[0], b[1], b[2]});
		Arbitrary<byte[]> rfc1918A = Arbitraries.bytes().array(byte[].class).ofSize(3)
			.map(b -> new byte[]{10, b[0], b[1], b[2]});
		Arbitrary<byte[]> rfc1918B = Arbitraries.integers().between(16, 31)
			.flatMap(b1 -> Arbitraries.bytes().array(byte[].class).ofSize(2)
				.map(b -> new byte[]{(byte) 172, b1.byteValue(), b[0], b[1]}));
		Arbitrary<byte[]> rfc1918C = Arbitraries.bytes().array(byte[].class).ofSize(2)
			.map(b -> new byte[]{(byte) 192, (byte) 168, b[0], b[1]});
		Arbitrary<byte[]> cgnat = Arbitraries.integers().between(64, 127)
			.flatMap(b1 -> Arbitraries.bytes().array(byte[].class).ofSize(2)
				.map(b -> new byte[]{100, b1.byteValue(), b[0], b[1]}));
		Arbitrary<byte[]> linkLocal = Arbitraries.bytes().array(byte[].class).ofSize(2)
			.map(b -> new byte[]{(byte) 169, (byte) 254, b[0], b[1]});
		Arbitrary<byte[]> aliMetadata = Arbitraries.just(new byte[]{100, 100, 100, (byte) 200});
		Arbitrary<byte[]> awsV6Metadata = Arbitraries.just(new byte[]{
			(byte) 0xfd, 0x00, 0x0e, (byte) 0xc2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x02, 0x54});
		return Arbitraries.oneOf(loopback, rfc1918A, rfc1918B, rfc1918C, cgnat, linkLocal, aliMetadata, awsV6Metadata);
	}

	@Provide
	Arbitrary<String> dangerousSchemes() {
		return Arbitraries.of("file", "gopher", "ftp", "dict", "ldap", "jar", "javascript", "data");
	}

	@Provide
	Arbitrary<String> adversarialEncodedHosts() {
		return Arbitraries.of(
			"2130706433",            // decimal 127.0.0.1
			"0x7f000001",            // hex 127.0.0.1
			"0177.0.0.1",            // octal 127.0.0.1
			"2852039166",            // decimal 169.254.169.254
			"[::ffff:169.254.169.254]",
			"[::ffff:127.0.0.1]",
			"[fd00:ec2::254]",
			"metadata.google.internal",
			"metadata.aws.internal",
			"instance-data"
		);
	}

	@Provide
	Arbitrary<String> cloudMetadataHosts() {
		return Arbitraries.of(
			"169.254.169.254",
			"100.100.100.200",
			"2852039166",
			"[::ffff:169.254.169.254]",
			"[fd00:ec2::254]",
			"metadata.google.internal",
			"metadata.aws.internal",
			"metadata.azure.internal",
			"instance-data"
		);
	}

	@Provide
	Arbitrary<String> tenantCodes() {
		return Arbitraries.integers().between(100001, 999999).map(String::valueOf);
	}

	@Provide
	Arbitrary<String> gatedSystemPaths() {
		return Arbitraries.of(
			"/system/user/page",
			"/system/role/page",
			"/system/dept/list",
			"/system/oauth-client/page",
			"/system/top-menu/list",
			"/system/api-key-log/page",
			"/system/api-log/page",
			"/system/error-log/page",
			"/system/usual-log/page",
			"/system/file/page",
			"/system/customer/page",
			"/system/ai/app/page",
			"/system/track/app/list",
			"/system/gis/layer/list"
		);
	}

	private static ReadOnlyReplicaAspect instantiateAspect(
			DataSource ds, ReadReplicaProperties props, TenantDataSourceRegistry registry) {
		TenantDataSourceResolver resolver =
			tenantId -> ReadReplicaSpiConfiguration.isPrimaryDataSource(registry, tenantId);
		return new ReadOnlyReplicaAspect(ds, props, resolver, null);
	}

	private static String invokeSelect(Method m, ReadOnlyReplicaAspect aspect, String requested) {
		try {
			return (String) m.invoke(aspect, requested);
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}
}
