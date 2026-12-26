package com.mugsun.boot.security;

import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.tool.exception.ServiceException;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * JDBC URL 注入/RCE 校验：保护独立数据源（G55/G71）与动态建表（G78）不被恶意 JDBC 连接串利用。
 * <p>拦截多方言高危连接参数（文件读写/反序列化/类加载 RCE 面）：MySQL 的 allowLoadLocalInfile/autoDeserialize/
 * queryInterceptors/detectCustomCollations、PostgreSQL 的 socketFactory/sslfactory/loggerFile、通用 socketFactory 等；
 * 并封禁内嵌库 scheme（h2/hsqldb/derby/sqlite 的 INIT/RUNSCRIPT/load_extension 面）。
 */
public final class JdbcUrlValidator {

	/** 高危参数键（小写精确匹配） */
	private static final Set<String> DENY_KEYS = Set.of(
		"autodeserialize", "allowloadlocalinfile", "allowlocalinfile", "allowurlinlocalinfile", "uselocalinfile",
		"queryinterceptors", "statementinterceptors", "exceptioninterceptors", "detectcustomcollations",
		"allowmultiqueries", "socketfactory", "socketfactoryarg", "serverrsapublickeyfile",
		"clientcertificatekeystoreurl", "propertiestransform", "sslfactory", "sslfactoryarg",
		"sslhostnameverifier", "sslpasswordcallback", "loggerfile", "init");

	/** 高危参数键子串（捕获变体/大小写混淆） */
	private static final List<String> DENY_KEY_SUBSTR = List.of(
		"deserial", "localinfile", "interceptor", "socketfactory", "runscript", "propertiestransform");

	/** 封禁的内嵌库 scheme（RUNSCRIPT/文件加载 RCE 面） */
	private static final Set<String> DENY_SCHEMES = Set.of("h2", "hsqldb", "derby", "sqlite", "log4jdbc");

	/** 云元数据保留主机名：无论任何环境与白名单，数据库都不可能运行在云元数据服务上 */
	private static final Set<String> METADATA_HOSTS = Set.of(
		"metadata.google.internal", "metadata.aws.internal", "metadata.azure.internal", "instance-data");

	private static final Pattern ORACLE_DESC_HOST = Pattern.compile("(?i)\\(\\s*HOST\\s*=\\s*([^\\s()]+)\\s*\\)");
	private static final byte[] METADATA_V6 = metadataV6();

	private JdbcUrlValidator() {
	}

	/** 校验 JDBC URL；含高危参数/封禁 scheme/云元数据地址抛异常。返回原 URL 便于链式使用。 */
	public static String validate(String url) {
		if (url == null || url.isBlank()) {
			throw new ServiceException("数据源连接串不能为空");
		}
		String u = url.trim();
		// 先做 URL 解码再校验，防 %61utoDeserialize 之类百分号编码绕过黑名单（驱动会解码）
		String decoded = decode(u);
		String lower = decoded.toLowerCase(Locale.ROOT);
		if (!lower.startsWith("jdbc:")) {
			throw new ServiceException("非法数据源连接串（须以 jdbc: 开头）");
		}
		int schemeEnd = lower.indexOf(':', 5);
		String scheme = schemeEnd != -1 ? lower.substring(5, schemeEnd) : lower.substring(5);
		if (DENY_SCHEMES.contains(scheme)) {
			throw new ServiceException(I18n.get("禁止使用内嵌库连接串（存在 RCE 风险）：{0}", scheme));
		}
		for (String key : paramKeys(decoded)) {
			String k = key.toLowerCase(Locale.ROOT);
			if (DENY_KEYS.contains(k)) {
				throw new ServiceException(I18n.get("数据源连接串含高危参数：{0}", key));
			}
			for (String bad : DENY_KEY_SUBSTR) {
				if (k.contains(bad)) {
					throw new ServiceException(I18n.get("数据源连接串含高危参数：{0}", key));
				}
			}
		}
		rejectCloudMetadata(decoded);
		return u;
	}

	/** 阻断指向云元数据服务（169.254.0.0/16、阿里云 100.100.100.200、AWS IPv6 fd00:ec2::254 及元数据主机名）的 JDBC SSRF */
	private static void rejectCloudMetadata(String decoded) {
		for (String rawHost : extractHosts(decoded)) {
			String host = stripBrackets(rawHost.trim().toLowerCase(Locale.ROOT));
			if (host.isEmpty()) {
				continue;
			}
			if (METADATA_HOSTS.contains(host)) {
				throw new ServiceException("数据源连接串禁止访问云元数据地址");
			}
			try {
				for (InetAddress addr : InetAddress.getAllByName(host)) {
					if (isCloudMetadata(addr)) {
						throw new ServiceException("数据源连接串禁止访问云元数据地址");
					}
				}
			} catch (ServiceException e) {
				throw e;
			} catch (Exception ignored) {
				// 离线/未配置 DNS 或非合法 IP 字面量时不阻断静态校验，真实建连时由网络/驱动层报错
			}
		}
	}

	/** 从主流 JDBC URL 中提取全部目标主机（支持 //host:port、多主机逗号分隔、user:pass@host、Oracle @host / DESCRIPTION HOST） */
	static Set<String> extractHosts(String url) {
		Set<String> hosts = new LinkedHashSet<>();
		int slash = url.indexOf("//");
		if (slash != -1) {
			String after = url.substring(slash + 2);
			int end = firstDelimiter(after);
			String authority = end != -1 ? after.substring(0, end) : after;
			int at = authority.lastIndexOf('@');
			if (at != -1) {
				authority = authority.substring(at + 1);
			}
			for (String item : authority.split(",")) {
				String h = hostWithoutPort(item.trim());
				if (!h.isEmpty()) {
					hosts.add(h);
				}
			}
		} else {
			int at = url.indexOf('@');
			if (at != -1) {
				String after = url.substring(at + 1).trim();
				if (!after.startsWith("(")) {
					int end = firstDelimiter(after);
					String authority = end != -1 ? after.substring(0, end) : after;
					for (String item : authority.split(",")) {
						String h = hostWithoutPort(item.trim());
						if (!h.isEmpty()) {
							hosts.add(h);
						}
					}
				}
			}
		}
		Matcher m = ORACLE_DESC_HOST.matcher(url);
		while (m.find()) {
			String h = stripBrackets(m.group(1).trim());
			if (!h.isEmpty()) {
				hosts.add(h);
			}
		}
		return hosts;
	}

	private static int firstDelimiter(String s) {
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (c == '/' || c == '?' || c == ';') {
				return i;
			}
		}
		return -1;
	}

	private static String hostWithoutPort(String authorityItem) {
		if (authorityItem.isEmpty()) {
			return "";
		}
		if (authorityItem.startsWith("[")) {
			int close = authorityItem.indexOf(']');
			return close != -1 ? authorityItem.substring(1, close) : "";
		}
		int colon = authorityItem.indexOf(':');
		return colon != -1 ? authorityItem.substring(0, colon) : authorityItem;
	}

	private static String stripBrackets(String h) {
		return h.startsWith("[") && h.endsWith("]") ? h.substring(1, h.length() - 1) : h;
	}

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
		int b0 = b[0] & 0xff, b1 = b[1] & 0xff, b2 = b[2] & 0xff, b3 = b[3] & 0xff;
		return (b0 == 169 && b1 == 254) || (b0 == 100 && b1 == 100 && b2 == 100 && b3 == 200);
	}

	private static byte[] embeddedV4(byte[] b) {
		// 注：IPv4-mapped IPv6（::ffff:a.b.c.d）由 JDK InetAddress.getByName/getByAddress 自动归一化为 4 字节 Inet4Address
		int off = -1;
		if (allZero(b, 0, 12) && !allZero(b, 12, 16)) {
			off = 12;
		} else if ((b[0] & 0xff) == 0x00 && (b[1] & 0xff) == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b
			&& allZero(b, 4, 12)) {
			off = 12;
		} else if ((b[0] & 0xff) == 0x20 && (b[1] & 0xff) == 0x02) {
			off = 2;
		}
		return off == -1 ? null : new byte[]{b[off], b[off + 1], b[off + 2], b[off + 3]};
	}

	private static boolean allZero(byte[] b, int from, int to) {
		for (int i = from; i < to; i++) {
			if (b[i] != 0) {
				return false;
			}
		}
		return true;
	}

	private static byte[] metadataV6() {
		try {
			return InetAddress.getByName("fd00:ec2::254").getAddress();
		} catch (java.net.UnknownHostException e) {
			throw new IllegalStateException(e);
		}
	}

	/** 尽力 URL 解码（多轮，抵御多层编码）；解码失败按原串处理 */
	static String decode(String s) {
		String cur = s;
		for (int i = 0; i < 3 && cur.indexOf('%') != -1; i++) {
			try {
				String next = java.net.URLDecoder.decode(cur, java.nio.charset.StandardCharsets.UTF_8);
				if (next.equals(cur)) {
					break;
				}
				cur = next;
			} catch (Exception e) {
				break;
			}
		}
		return cur;
	}

	/** 提取参数键：'?' 后 '&' 分隔的查询参数 + 首个 ';' 后 ';'/'&' 分隔的属性（覆盖 MySQL/PG/达梦/金仓） */
	private static List<String> paramKeys(String url) {
		List<String> keys = new ArrayList<>();
		StringBuilder params = new StringBuilder();
		int q = url.indexOf('?');
		if (q != -1) {
			params.append(url.substring(q + 1));
		}
		int semi = url.indexOf(';');
		if (semi != -1) {
			params.append(url.substring(semi));
		}
		for (String seg : params.toString().split("[&;]")) {
			int eq = seg.indexOf('=');
			String k = (eq != -1 ? seg.substring(0, eq) : seg).trim();
			if (!k.isEmpty()) {
				keys.add(k);
			}
		}
		return keys;
	}
}
