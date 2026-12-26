package com.mugsun.boot.security;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 分页条数上限架构守卫：扫描 core / ai / gis / track 全部源码，禁止裸传未封顶的 pageSize 进入 .paginate(...)。
 * <p>合规形态：
 * 1) 目标 pageSize 实参直接经 PageBounds.size(...) / Math.min(pageSize, ...) / QUERY_PAGE_SIZE_MAX / 小常量字面量收敛；
 * 2) 或同一方法内、调用前 35 行内有显式 pageSize > 上限拒绝校验（如 MessageController.myPage）。
 */
class PaginatePageSizeGuardTest {

	private static final List<String> MODULES = List.of(
		"mugsun-boot-core",
		"mugsun-boot-ai",
		"mugsun-boot-gis",
		"mugsun-boot-track"
	);

	private static final Pattern PAGINATE_HEAD = Pattern.compile("([\\w.$]+)\\.paginate\\s*\\(");
	private static final Pattern BOUNDED_EXPR = Pattern.compile(
		"PageBounds\\.size\\s*\\(|Math\\.min\\s*\\(|QUERY_PAGE_SIZE_MAX|^\\d{1,3}L?$");
	private static final Pattern EXPLICIT_GUARD = Pattern.compile(
		"pageSize\\s*>\\s*\\d+|PageBounds\\.size\\s*\\(\\s*pageSize|Math\\.min\\s*\\(\\s*pageSize");

	@Test
	void everyPaginateCallMustBoundPageSize() throws IOException {
		Path repoRoot = findRepoRoot();
		List<String> violations = new ArrayList<>();
		int totalCalls = 0;

		for (String module : MODULES) {
			Path srcRoot = repoRoot.resolve(module).resolve("src/main/java");
			if (!Files.isDirectory(srcRoot)) {
				continue;
			}
			try (Stream<Path> walk = Files.walk(srcRoot)) {
				List<Path> files = walk.filter(p -> p.toString().endsWith(".java")).sorted().toList();
				for (Path file : files) {
					String content = Files.readString(file);
					if (!content.contains(".paginate(")) {
						continue;
					}
					String rel = repoRoot.relativize(file).toString().replace('\\', '/');
					ScanResult res = scanSource(rel, content);
					totalCalls += res.totalCalls;
					violations.addAll(res.violations);
				}
			}
		}

		assertThat(totalCalls).as("守卫必须扫到真实 paginate 调用，防空转").isGreaterThan(30);
		assertThat(violations)
			.as("所有 .paginate(...) 必须封顶 pageSize（推荐 PageBounds.size(pageSize)），防止超大 pageSize 拖垮数据库与 JVM 堆")
			.isEmpty();
	}

	@Test
	void guardCatchesUnboundedCallsEvenWithNestedParenthesesOrDbPaginate() {
		String badNested = """
			public Page<User> page(long pageNum, long pageSize) {
				return mapper.paginate(PageBounds.num(pageNum), pageSize, query);
			}
			""";
		assertThat(scanSource("BadNested.java", badNested).violations).hasSize(1);

		String badArithmetic = """
			public Page<User> page(long pageNum, long pageSize) {
				return mapper.paginate(pageNum, pageSize + 1, query);
			}
			""";
		assertThat(scanSource("BadArith.java", badArithmetic).violations).hasSize(1);

		String badDbPaginate = """
			public Page<Row> page(String tbl, long pageNum, long pageSize) {
				return Db.paginate(tbl, 1, pageSize, qw);
			}
			""";
		assertThat(scanSource("BadDb.java", badDbPaginate).violations).hasSize(1);

		String goodNested = """
			public Page<User> page(long pageNum, long pageSize) {
				return mapper.paginate(PageBounds.num(pageNum), PageBounds.size(pageSize), query);
			}
			""";
		assertThat(scanSource("GoodNested.java", goodNested).violations).isEmpty();
	}

	private record ScanResult(int totalCalls, List<String> violations) {}

	static ScanResult scanSource(String rel, String content) {
		List<String> violations = new ArrayList<>();
		int totalCalls = 0;
		String[] lines = content.split("\\R", -1);
		Matcher m = PAGINATE_HEAD.matcher(content);
		while (m.find()) {
			String receiver = m.group(1);
			int openParen = m.end() - 1;
			int closeParen = findMatchingParen(content, openParen);
			if (closeParen < 0) {
				violations.add(rel + ":" + lineNumberAt(content, m.start()) + " -> 无法解析 .paginate(...) 括号匹配");
				continue;
			}
			totalCalls++;
			String args = content.substring(openParen + 1, closeParen);
			List<String> split = splitTopLevelArgs(args);
			boolean isDbPaginate = receiver.equals("Db") || receiver.endsWith(".Db");
			int pageSizeIdx = isDbPaginate ? 2 : 1;
			int lineIdx = lineNumberAt(content, m.start()) - 1;
			if (split.size() <= pageSizeIdx) {
				violations.add(rel + ":" + (lineIdx + 1) + " -> .paginate(...) 实参不足，无法校验 pageSize 上限: `" + args.trim() + "`");
				continue;
			}
			String pageSizeArg = split.get(pageSizeIdx).trim();
			if (BOUNDED_EXPR.matcher(pageSizeArg).find()) {
				continue;
			}
			int lookbackStart = Math.max(0, lineIdx - 35);
			StringBuilder ctx = new StringBuilder();
			for (int i = lineIdx; i >= lookbackStart; i--) {
				ctx.insert(0, lines[i] + '\n');
				if (i < lineIdx && (lines[i].matches("^\\t(public|private|protected)\\s+.*\\(.*")
					|| lines[i].equals("\t}"))) {
					break;
				}
			}
			if (!EXPLICIT_GUARD.matcher(ctx.toString()).find()) {
				violations.add(rel + ":" + (lineIdx + 1) + " -> paginate pageSize arg = `" + pageSizeArg + "`");
			}
		}
		return new ScanResult(totalCalls, violations);
	}

	private static int findMatchingParen(String s, int openIdx) {
		int depth = 0;
		boolean inString = false;
		boolean inChar = false;
		for (int i = openIdx; i < s.length(); i++) {
			char c = s.charAt(i);
			if (inString) {
				if (c == '\\') i++;
				else if (c == '"') inString = false;
				continue;
			}
			if (inChar) {
				if (c == '\\') i++;
				else if (c == '\'') inChar = false;
				continue;
			}
			if (c == '"') inString = true;
			else if (c == '\'') inChar = true;
			else if (c == '(') depth++;
			else if (c == ')') {
				depth--;
				if (depth == 0) return i;
			}
		}
		return -1;
	}

	private static List<String> splitTopLevelArgs(String args) {
		List<String> parts = new ArrayList<>();
		int depth = 0;
		boolean inString = false;
		boolean inChar = false;
		int start = 0;
		for (int i = 0; i < args.length(); i++) {
			char c = args.charAt(i);
			if (inString) {
				if (c == '\\') i++;
				else if (c == '"') inString = false;
				continue;
			}
			if (inChar) {
				if (c == '\\') i++;
				else if (c == '\'') inChar = false;
				continue;
			}
			if (c == '"') inString = true;
			else if (c == '\'') inChar = true;
			else if (c == '(') depth++;
			else if (c == ')') depth--;
			else if (c == ',' && depth == 0) {
				parts.add(args.substring(start, i));
				start = i + 1;
			}
		}
		parts.add(args.substring(start));
		return parts;
	}

	private static int lineNumberAt(String content, int offset) {
		int line = 1;
		for (int i = 0; i < offset; i++) {
			if (content.charAt(i) == '\n') line++;
		}
		return line;
	}

	private static Path findRepoRoot() {
		Path dir = Path.of("").toAbsolutePath();
		while (dir != null) {
			if (Files.isDirectory(dir.resolve("mugsun-boot-core"))) {
				return dir;
			}
			dir = dir.getParent();
		}
		throw new IllegalStateException("找不到 mugsun-boot 仓库根目录");
	}
}
