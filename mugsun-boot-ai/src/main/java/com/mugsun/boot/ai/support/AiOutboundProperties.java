package com.mugsun.boot.ai.support;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * AI 出站请求（模型调用 / 知识库抓取 / 渠道 Webhook / MCP 远程）安全配置。
 * <ul>
 *   <li>{@code mugsun.ai.outbound.allow-hosts}：白名单主机，支持精确主机与 {@code *.example.com} 通配；
 *       命中白名单的主机跳过内网地址拦截（如本地 Ollama、内网 MCP）。默认空 = 全部走 SSRF 校验。</li>
 *   <li>{@code mugsun.ai.outbound.allow-benchmark-net}：是否放行 198.18.0.0/15 基准测试段（默认 false；
 *       仅开发/测试环境经 Clash / Surge fake-ip 出网时显式开启）。</li>
 *   <li>{@code mugsun.ai.outbound.proxy.*}：可选平台级出站代理（默认关闭）；启用时目标 URL 仍在发请求前强制过 SSRF 校验。</li>
 * </ul>
 */
@Component
@ConfigurationProperties(prefix = "mugsun.ai.outbound")
public class AiOutboundProperties {

	private List<String> allowHosts = new ArrayList<>();

	/** 非白名单主机允许的端口；默认只放 80/443，空列表表示不限 */
	private List<Integer> allowedPorts = new ArrayList<>(List.of(80, 443));

	/** 是否放行解析到 198.18.0.0/15 的地址（默认拦截）。仅在服务端出网经 Clash / Surge 等 fake-ip 代理时开启 */
	private boolean allowBenchmarkNet = false;

	/** 可选平台级出站代理（默认关闭；企业内网经出口代理访问外部模型时开启） */
	private ProxyConfig proxy = new ProxyConfig();

	public List<Integer> getAllowedPorts() {
		return allowedPorts;
	}

	public void setAllowedPorts(List<Integer> allowedPorts) {
		this.allowedPorts = allowedPorts == null ? new ArrayList<>() : allowedPorts;
	}

	public List<String> getAllowHosts() {
		return allowHosts;
	}

	public void setAllowHosts(List<String> allowHosts) {
		this.allowHosts = allowHosts == null ? new ArrayList<>() : allowHosts;
	}

	public boolean isAllowBenchmarkNet() {
		return allowBenchmarkNet;
	}

	public void setAllowBenchmarkNet(boolean allowBenchmarkNet) {
		this.allowBenchmarkNet = allowBenchmarkNet;
	}

	public ProxyConfig getProxy() {
		return proxy;
	}

	public void setProxy(ProxyConfig proxy) {
		this.proxy = proxy == null ? new ProxyConfig() : proxy;
	}

	/** 校验并返回规范化 URL；不合规抛 ServiceException。 */
	public String guard(String url) {
		return UrlSafetyGate.guard(url, allowHosts, allowedPorts, allowBenchmarkNet, UrlSafetyGate.SYSTEM_RESOLVER);
	}

	/** 平台级出站代理配置（yaml 注入，租户不可改） */
	public static class ProxyConfig {

		private boolean enabled = false;

		/** 代理类型：http（默认） / socks4 / socks5 */
		private String type = "http";

		private String host = "";

		private int port = 0;

		private String username = "";

		private String password = "";

		/** 不走代理的主机清单（支持精确主机与 *.example.com 通配） */
		private List<String> nonProxyHosts = new ArrayList<>();

		public boolean isEnabled() {
			return enabled;
		}

		public void setEnabled(boolean enabled) {
			this.enabled = enabled;
		}

		public String getType() {
			return type;
		}

		public void setType(String type) {
			this.type = (type == null || type.isBlank()) ? "http" : type.trim();
		}

		public String getHost() {
			return host;
		}

		public void setHost(String host) {
			this.host = host == null ? "" : host.trim();
		}

		public int getPort() {
			return port;
		}

		public void setPort(int port) {
			this.port = port;
		}

		public String getUsername() {
			return username;
		}

		public void setUsername(String username) {
			this.username = username == null ? "" : username;
		}

		public String getPassword() {
			return password;
		}

		public void setPassword(String password) {
			this.password = password == null ? "" : password;
		}

		public List<String> getNonProxyHosts() {
			return nonProxyHosts;
		}

		public void setNonProxyHosts(List<String> nonProxyHosts) {
			this.nonProxyHosts = nonProxyHosts == null ? new ArrayList<>() : nonProxyHosts;
		}

		public boolean isActive() {
			return enabled && host != null && !host.isBlank() && port > 0 && port <= 65535;
		}
	}
}
