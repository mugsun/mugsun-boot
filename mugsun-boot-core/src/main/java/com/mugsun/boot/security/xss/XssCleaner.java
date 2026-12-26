package com.mugsun.boot.security.xss;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Attribute;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.parser.Parser;
import org.springframework.web.util.HtmlUtils;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 入站 XSS 检测与清洗工具（基于 Jsoup 解析树，不依赖脆弱的单条正则）。
 * <ul>
 *   <li>{@link XssMode#ESCAPE}：对全部输入做 HTML 实体转义；</li>
 *   <li>{@link XssMode#REJECT}：命中危险标签、事件属性或脚本协议时抛 {@link XssViolationException}，普通文本（如 {@code a < 10 && b > 5}）放行；</li>
 *   <li>{@link XssMode#CLEAN}：无危险特征时原样返回（不误伤普通 {@code < > &}），命中危险特征时递归移除危险节点/属性并保留安全正文。</li>
 * </ul>
 */
public final class XssCleaner {

	private static final Set<String> DANGEROUS_TAGS = Set.of(
		"script", "iframe", "object", "embed", "applet", "base", "form", "link", "style", "meta", "frame", "frameset"
	);

	private static final Pattern DANGEROUS_URI = Pattern.compile(
		"^(javascript|vbscript|livescript|mocha):|^data:\\s*text/html",
		Pattern.CASE_INSENSITIVE
	);

	/** 纯文本中直接携带脚本协议（即使未包在标签里） */
	private static final Pattern RAW_SCRIPT_PROTOCOL = Pattern.compile(
		"(?i)(?:^|[\\s\"'(=])(?:javascript|vbscript)\\s*:"
	);

	/** 残缺未闭合标签或标签内事件属性特征（仅在含 {@code <} 的片段中匹配，避免误伤普通英文单词） */
	private static final Pattern INLINE_EVENT_OR_TAG = Pattern.compile(
		"(?is)<\\s*/?\\s*(script|iframe|object|embed|applet|base|meta|svg|math)\\b|<[^>]*(?:\\s|/)on[a-z]{2,24}\\s*="
	);

	/** 成对或单独出现的危险标签（先于 DOM 解析清理，防止 <scr<script>ipt> 嵌套拼装绕过） */
	private static final Pattern NESTED_DANGEROUS_TAG = Pattern.compile(
		"(?is)<\\s*(script|iframe|object|embed|applet|style)\\b[^>]*>.*?</\\s*\\1\\s*>|<\\s*/?\\s*(script|iframe|object|embed|applet|base|meta|style)\\b[^>]*>"
	);

	private XssCleaner() {
	}

	/** 按指定模式处理单个入站字符串值 */
	public static String process(String fieldName, String value, XssMode mode) {
		if (value == null || value.isEmpty()) {
			return value;
		}
		XssMode effective = mode == null ? XssMode.CLEAN : mode;
		return switch (effective) {
			case ESCAPE -> HtmlUtils.htmlEscape(value);
			case REJECT -> {
				if (containsDangerousXss(value)) {
					throw new XssViolationException(fieldName);
				}
				yield value;
			}
			case CLEAN -> clean(value);
		};
	}

	/** 判断字符串是否包含可执行 XSS 负载（脚本标签、事件属性、危险协议等） */
	public static boolean containsDangerousXss(String raw) {
		if (raw == null || raw.isEmpty()) {
			return false;
		}
		String decoded = Parser.unescapeEntities(raw, false);
		if (RAW_SCRIPT_PROTOCOL.matcher(raw).find() || RAW_SCRIPT_PROTOCOL.matcher(decoded).find()) {
			return true;
		}
		if (raw.indexOf('<') < 0 && decoded.indexOf('<') < 0) {
			return false;
		}
		return hasDangerousNode(raw) || (!decoded.equals(raw) && hasDangerousNode(decoded));
	}

	private static boolean hasDangerousNode(String candidate) {
		Document doc = Jsoup.parseBodyFragment(candidate);
		for (Element el : doc.body().getAllElements()) {
			if (el == doc.body()) {
				continue;
			}
			String tag = el.normalName();
			if (DANGEROUS_TAGS.contains(tag)) {
				return true;
			}
			for (Attribute attr : el.attributes()) {
				String key = attr.getKey().toLowerCase(Locale.ROOT);
				if (key.startsWith("on")) {
					return true;
				}
				String val = compactControlAndSpace(Parser.unescapeEntities(attr.getValue(), true));
				if (DANGEROUS_URI.matcher(val).find()) {
					return true;
				}
				if ("style".equals(key) && val.toLowerCase(Locale.ROOT).contains("expression(")) {
					return true;
				}
			}
		}
		return INLINE_EVENT_OR_TAG.matcher(candidate).find();
	}

	/**
	 * 清理危险 XSS 内容：无危险特征原样返回，避免破坏普通文本中的 {@code < > &}；
	 * 命中危险特征时解析 DOM 移除危险节点与危险属性，并循环清理至稳定（防止嵌套拼装绕过）。
	 */
	public static String clean(String raw) {
		if (raw == null || raw.isEmpty() || !containsDangerousXss(raw)) {
			return raw;
		}
		String current = raw;
		for (int round = 0; round < 4; round++) {
			String next = cleanOnce(current);
			if (next.equals(current)) {
				break;
			}
			current = next;
			if (!containsDangerousXss(current)) {
				break;
			}
		}
		// 若极端嵌套仍残留脚本协议字样，剔除协议头兜底
		if (RAW_SCRIPT_PROTOCOL.matcher(current).find()) {
			current = current.replaceAll("(?i)(javascript|vbscript)\\s*:", "");
		}
		return current;
	}

	private static String cleanOnce(String input) {
		String preCleaned = input;
		for (int i = 0; i < 4; i++) {
			String next = NESTED_DANGEROUS_TAG.matcher(preCleaned).replaceAll("");
			if (next.equals(preCleaned)) {
				break;
			}
			preCleaned = next;
		}
		Document doc = Jsoup.parseBodyFragment(preCleaned);
		doc.outputSettings().prettyPrint(false);
		for (Element el : doc.body().getAllElements()) {
			if (el == doc.body()) {
				continue;
			}
			if (DANGEROUS_TAGS.contains(el.normalName())) {
				el.remove();
				continue;
			}
			for (Attribute attr : el.attributes().asList()) {
				String key = attr.getKey().toLowerCase(Locale.ROOT);
				String val = compactControlAndSpace(Parser.unescapeEntities(attr.getValue(), true));
				if (key.startsWith("on")
					|| DANGEROUS_URI.matcher(val).find()
					|| ("style".equals(key) && val.toLowerCase(Locale.ROOT).contains("expression("))) {
					el.removeAttr(attr.getKey());
				}
			}
		}
		// 移除危险结构后取纯文本（对于本来不含危险结构的输入上面已提前原样返回）
		String result = doc.body().text();
		return result;
	}

	private static String compactControlAndSpace(String value) {
		if (value == null || value.isEmpty()) {
			return "";
		}
		StringBuilder sb = new StringBuilder(value.length());
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			if (c > ' ') {
				sb.append(c);
			}
		}
		return sb.toString();
	}
}
