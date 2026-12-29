package com.mugsun.boot.ai.support;

import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.transport.ProxyProvider;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * AI 模块所有「地址可由用户配置」的出站 WebClient（模型调用 / 知识库抓取 / 渠道 Webhook / MCP 远程 / 工作流 HTTP 节点）。
 * <ul>
 *   <li>每个请求发出前强制 {@link UrlSafetyGate#guard}（含 IP 字面量、端口）——新增调用点漏写前置校验也拦得住；</li>
 *   <li>建连解析走 {@link GuardedAddressResolverGroup}：解析后即校验、钉住校验过的 IP 连接（防 DNS rebinding）；</li>
 *   <li>禁止自动跟随重定向（3xx 原样返回）；</li>
 *   <li>支持平台级可选出站代理（{@code mugsun.ai.outbound.proxy.*}），默认关闭；开启后目标 URL 仍在发请求前强制过 SSRF 校验。</li>
 * </ul>
 * 内网地址只能经平台级配置 {@code mugsun.ai.outbound.allow-hosts} 放行（yaml，租户不可配）。
 */
@Component
public class OutboundWebClientFactory {

	private final WebClient.Builder builder;
	private final AiOutboundProperties properties;
	private volatile UrlSafetyGate.HostResolver resolver = UrlSafetyGate.SYSTEM_RESOLVER;

	public OutboundWebClientFactory(WebClient.Builder builder, AiOutboundProperties properties) {
		this.builder = builder;
		this.properties = properties;
	}

	/** 测试注入假 DNS */
	void setResolver(UrlSafetyGate.HostResolver resolver) {
		this.resolver = resolver;
	}

	/** 按 mugsun.ai.outbound.allow-hosts 白名单放行内网主机 */
	public WebClient create() {
		return build(properties::getAllowHosts);
	}

	/** 不带白名单（工作流 HTTP 节点沿用原语义：一律禁内网） */
	public WebClient createStrict() {
		return build(List::of);
	}

	private WebClient build(Supplier<Collection<String>> allowHosts) {
		UrlSafetyGate.HostResolver dns = resolver;
		AiOutboundProperties.ProxyConfig proxy = properties.getProxy();
		boolean useProxy = proxy != null && proxy.isActive();

		// 建连解析器白名单：启用平台级代理时仅额外放行代理服务器自身主机（云元数据仍恒拦），
		// 目标请求 URL 仍严格按 allowHosts 在 guardEach 中逐次校验，租户无法借代理探测内网或代理自身。
		Supplier<Collection<String>> resolverAllowHosts = useProxy
			? () -> withProxyHost(allowHosts.get(), proxy.getHost())
			: allowHosts;

		HttpClient http = HttpClient.create()
			.resolver(new GuardedAddressResolverGroup(resolverAllowHosts, properties::isAllowBenchmarkNet, dns))
			.followRedirect(false);

		if (useProxy) {
			ProxyProvider.Proxy proxyType = parseProxyType(proxy.getType());
			String nonProxyRegex = toNonProxyHostsRegex(proxy.getNonProxyHosts());
			http = http.proxy(spec -> {
				ProxyProvider.Builder pb = spec.type(proxyType)
					.host(proxy.getHost())
					.port(proxy.getPort());
				if (proxy.getUsername() != null && !proxy.getUsername().isBlank()) {
					pb.username(proxy.getUsername())
						.password(k -> proxy.getPassword() == null ? "" : proxy.getPassword());
				}
				if (nonProxyRegex != null) {
					pb.nonProxyHosts(nonProxyRegex);
				}
			});
		}

		ExchangeFilterFunction guardEach = ExchangeFilterFunction.ofRequestProcessor(request ->
			Mono.fromCallable(() -> {
				UrlSafetyGate.guard(request.url().toString(), allowHosts.get(), properties.getAllowedPorts(),
					properties.isAllowBenchmarkNet(), dns);
				return request;
			}));
		return builder.clone()
			.clientConnector(new ReactorClientHttpConnector(http))
			.filter(guardEach)
			.build();
	}

	private static Collection<String> withProxyHost(Collection<String> base, String proxyHost) {
		List<String> merged = new ArrayList<>();
		if (base != null) {
			merged.addAll(base);
		}
		if (proxyHost != null && !proxyHost.isBlank()) {
			merged.add(proxyHost.trim());
		}
		return merged;
	}

	private static ProxyProvider.Proxy parseProxyType(String raw) {
		String t = raw == null ? "http" : raw.trim().toLowerCase(Locale.ROOT);
		return switch (t) {
			case "socks4" -> ProxyProvider.Proxy.SOCKS4;
			case "socks5" -> ProxyProvider.Proxy.SOCKS5;
			default -> ProxyProvider.Proxy.HTTP;
		};
	}

	/** 将主机列表（支持精确主机与 *.example.com）转为 Reactor Netty nonProxyHosts 正则 */
	static String toNonProxyHostsRegex(Collection<String> hosts) {
		if (hosts == null || hosts.isEmpty()) {
			return null;
		}
		List<String> parts = new ArrayList<>();
		for (String raw : hosts) {
			if (raw == null || raw.isBlank()) {
				continue;
			}
			String h = raw.trim().toLowerCase(Locale.ROOT);
			if (h.startsWith("*.")) {
				parts.add(".*\\." + Pattern.quote(h.substring(2)));
			} else {
				parts.add(Pattern.quote(h));
			}
		}
		return parts.isEmpty() ? null : "(?i)^(" + String.join("|", parts) + ")$";
	}
}
