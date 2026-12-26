package com.mugsun.boot.security;

import com.mugsun.core.tool.exception.ServiceException;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 出站目标地址 SSRF 校验器：供对象存储连通性探测等服务端主动外连场景共用。
 * <p>仅放行 {@code http}/{@code https} 协议，默认拒绝回环、私网、链路本地、保留网段及云元数据地址；
 * 命中白名单（精确主机或 {@code *.example.com} 通配）可放行内网/回环服务，但云元数据地址无论是否配置白名单均无条件阻断。
 * 校验后返回已解析的 {@link ResolvedEndpoint} 供调用方直连已校验 IP，消除校验与连接之间的 DNS Rebinding 窗口。
 */
public final class OutboundUrlValidator {

	/** 主机解析器，测试可注入以避免依赖真实 DNS */
	@FunctionalInterface
	public interface HostResolver {
		InetAddress[] resolve(String host) throws UnknownHostException;
	}

	/** 已通过校验的目标端点（包含不可变/防御拷贝的解析地址列表） */
	public static final class ResolvedEndpoint {
		private final URI uri;
		private final InetAddress[] addresses;
		private final int port;

		ResolvedEndpoint(URI uri, InetAddress[] addresses, int port) {
			this.uri = uri;
			this.addresses = addresses.clone();
			this.port = port;
		}

		public URI uri() {
			return uri;
		}

		public InetAddress[] addresses() {
			return addresses.clone();
		}

		public InetAddress primaryAddress() {
			return addresses[0];
		}

		public int port() {
			return port;
		}
	}

	public static final HostResolver SYSTEM_RESOLVER = InetAddress::getAllByName;

	private static final Set<String> METADATA_HOSTS = Set.of(
		"metadata.google.internal",
		"metadata.aws.internal",
		"metadata.azure.internal",
		"instance-data"
	);

	private static final Set<String> INTERNAL_HOSTS = Set.of(
		"localhost"
	);

	private static final byte[] METADATA_V6 = metadataV6();

	private OutboundUrlValidator() {
	}

	/** 使用默认空白名单和系统 DNS 校验并解析出站地址 */
	public static ResolvedEndpoint resolveSafe(String rawUrl) {
		return resolveSafe(rawUrl, List.of(), SYSTEM_RESOLVER);
	}

	/** 校验出站 URL 并返回已校验的解析结果；任一地址命中禁止网段即整体拒绝（400 ServiceException） */
	public static ResolvedEndpoint resolveSafe(String rawUrl, Collection<String> allowHosts, HostResolver resolver) {
		if (rawUrl == null || rawUrl.isBlank()) {
			throw new ServiceException("目标地址不能为空");
		}
		URI uri;
		try {
			uri = URI.create(rawUrl.trim());
		} catch (Exception e) {
			throw new ServiceException("目标地址格式不正确，请填写 http:// 或 https:// 开头的地址");
		}
		String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
		if (!"http".equals(scheme) && !"https".equals(scheme)) {
			throw new ServiceException("目标地址仅支持 http 或 https 协议");
		}
		String host = uri.getHost();
		if (host == null || host.isBlank()) {
			throw new ServiceException("目标地址缺少主机名");
		}
		int port = uri.getPort();
		if (port < 0) {
			port = "https".equals(scheme) ? 443 : 80;
		} else if (port < 1 || port > 65535) {
			throw new ServiceException("目标地址格式不正确，请填写 http:// 或 https:// 开头的地址");
		}

		String hostLower = stripBrackets(host.trim().toLowerCase(Locale.ROOT));
		if (METADATA_HOSTS.contains(hostLower)) {
			throw new ServiceException("目标地址禁止访问云元数据地址");
		}

		boolean allowed = isAllowed(hostLower, allowHosts);
		if (!allowed && (INTERNAL_HOSTS.contains(hostLower)
			|| hostLower.endsWith(".localhost")
			|| hostLower.endsWith(".local")
			|| hostLower.endsWith(".internal"))) {
			throw new ServiceException("目标地址禁止访问内网或回环地址，如需连接内网服务请联系管理员加入出站白名单");
		}

		HostResolver effectiveResolver = resolver == null ? SYSTEM_RESOLVER : resolver;
		InetAddress[] addrs;
		try {
			addrs = isIpLiteral(hostLower)
				? new InetAddress[]{InetAddress.getByName(hostLower)}
				: effectiveResolver.resolve(hostLower);
		} catch (Exception e) {
			throw new ServiceException("目标地址主机解析失败");
		}
		if (addrs == null || addrs.length == 0) {
			throw new ServiceException("目标地址主机解析失败");
		}
		for (InetAddress addr : addrs) {
			if (addr == null || isCloudMetadata(addr)) {
				throw new ServiceException("目标地址禁止访问云元数据地址");
			}
		}
		if (!allowed) {
			for (InetAddress addr : addrs) {
				if (isPrivate(addr)) {
					throw new ServiceException("目标地址禁止访问内网或回环地址，如需连接内网服务请联系管理员加入出站白名单");
				}
			}
		}
		return new ResolvedEndpoint(uri, addrs, port);
	}

	/** 白名单匹配：精确主机（忽略大小写），或 {@code *.example.com} 匹配任意子域 */
	public static boolean isAllowed(String host, Collection<String> allowHosts) {
		if (host == null || allowHosts == null || allowHosts.isEmpty()) {
			return false;
		}
		String h = stripBrackets(host.trim().toLowerCase(Locale.ROOT));
		for (String raw : allowHosts) {
			if (raw == null || raw.isBlank()) {
				continue;
			}
			String p = stripBrackets(raw.trim().toLowerCase(Locale.ROOT));
			if (p.startsWith("*.")) {
				String suffix = p.substring(1);
				if (h.endsWith(suffix) && h.length() > suffix.length()) {
					return true;
				}
			} else if (p.equals(h)) {
				return true;
			}
		}
		return false;
	}

	static boolean isIpLiteral(String host) {
		if (host.indexOf(':') >= 0) {
			return true;
		}
		String[] parts = host.split("\\.", -1);
		if (parts.length != 4) {
			return false;
		}
		for (String part : parts) {
			if (part.isEmpty() || part.length() > 3) {
				return false;
			}
			int val = 0;
			for (int i = 0; i < part.length(); i++) {
				char c = part.charAt(i);
				if (c < '0' || c > '9') {
					return false;
				}
				val = val * 10 + (c - '0');
			}
			if (val > 255) {
				return false;
			}
		}
		return true;
	}

	/** 云元数据地址（无条件阻断）：169.254.0.0/16、阿里云 100.100.100.200、AWS IPv6 fd00:ec2::254 及 IPv6 内嵌写法 */
	static boolean isCloudMetadata(InetAddress addr) {
		byte[] b = addr.getAddress();
		if (b.length == 16) {
			if (Arrays.equals(b, METADATA_V6)) {
				return true;
			}
			b = embeddedV4(b);
			if (b == null) {
				return false;
			}
		}
		int b0 = b[0] & 0xff;
		int b1 = b[1] & 0xff;
		int b2 = b[2] & 0xff;
		int b3 = b[3] & 0xff;
		return (b0 == 169 && b1 == 254) || (b0 == 100 && b1 == 100 && b2 == 100 && b3 == 200);
	}

	static boolean isPrivate(InetAddress addr) {
		if (addr.isAnyLocalAddress() || addr.isLoopbackAddress() || addr.isLinkLocalAddress()
			|| addr.isSiteLocalAddress() || addr.isMulticastAddress()) {
			return true;
		}
		byte[] b = addr.getAddress();
		if (b.length == 4) {
			return isPrivateV4(b, 0);
		}
		if (b.length == 16) {
			if ((b[0] & 0xfe) == 0xfc) {
				return true;
			}
			if ((b[0] & 0xff) == 0xfe && (b[1] & 0xc0) != 0) {
				return true;
			}
			if (allZero(b, 0, 12)) {
				return true;
			}
			byte[] v4 = embeddedV4(b);
			if (v4 != null) {
				return isPrivateV4(v4, 0);
			}
			if ((b[0] & 0xff) == 0x20 && (b[1] & 0xff) == 0x01
				&& (((b[2] & 0xff) == 0x0d && (b[3] & 0xff) == 0xb8) || (b[2] == 0 && b[3] == 0))) {
				return true;
			}
			return false;
		}
		return true;
	}

	private static boolean isPrivateV4(byte[] b, int off) {
		int b0 = b[off] & 0xff;
		int b1 = b[off + 1] & 0xff;
		int b2 = b[off + 2] & 0xff;
		return b0 == 0
			|| b0 == 10
			|| b0 == 127
			|| (b0 == 100 && b1 >= 64 && b1 <= 127)
			|| (b0 == 169 && b1 == 254)
			|| (b0 == 172 && b1 >= 16 && b1 <= 31)
			|| (b0 == 192 && b1 == 168)
			|| (b0 == 192 && b1 == 0 && b2 == 0)
			|| (b0 == 192 && b1 == 0 && b2 == 2)
			|| (b0 == 192 && b1 == 88 && b2 == 99)
			|| (b0 == 198 && b1 == 51 && b2 == 100)
			|| (b0 == 203 && b1 == 0 && b2 == 113)
			|| (b0 == 198 && (b1 == 18 || b1 == 19))
			|| b0 >= 224;
	}

	private static byte[] embeddedV4(byte[] b) {
		if (b.length != 16) {
			return null;
		}
		int off = -1;
		if (allZero(b, 0, 10) && (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff) {
			off = 12;
		} else if (allZero(b, 0, 12) && !allZero(b, 12, 16)) {
			off = 12;
		} else if ((b[0] & 0xff) == 0x00 && (b[1] & 0xff) == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b
			&& allZero(b, 4, 12)) {
			off = 12;
		} else if ((b[0] & 0xff) == 0x20 && (b[1] & 0xff) == 0x02) {
			off = 2;
		}
		return off < 0 ? null : new byte[]{b[off], b[off + 1], b[off + 2], b[off + 3]};
	}

	private static boolean allZero(byte[] b, int from, int to) {
		for (int i = from; i < to; i++) {
			if (b[i] != 0) {
				return false;
			}
		}
		return true;
	}

	private static String stripBrackets(String h) {
		return h.startsWith("[") && h.endsWith("]") ? h.substring(1, h.length() - 1) : h;
	}

	private static byte[] metadataV6() {
		try {
			return InetAddress.getByName("fd00:ec2::254").getAddress();
		} catch (UnknownHostException e) {
			throw new IllegalStateException(e);
		}
	}
}
