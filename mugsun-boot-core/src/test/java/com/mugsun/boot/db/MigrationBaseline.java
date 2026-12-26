package com.mugsun.boot.db;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 读统一单基线迁移脚本（测试用）。每套库保留一份 SQL 单基线，各逻辑段前以
 * {@code -- section: <name>} 标记；{@link #section} 按段名取出对应片段。
 */
public final class MigrationBaseline {

	/** 主库基线的文件名，全部六套方言目录同名 */
	public static final String MAIN = "V1__baseline.sql";

	/** 埋点库基线的文件名（PG 与 MySQL 目录同名） */
	public static final String TRACK = "T1__baseline.sql";

	private static final Pattern MARK = Pattern.compile("(?m)^-- ={20,}\\R-- section: (\\S+)\\R-- ={20,}\\R");

	private MigrationBaseline() {
	}

	/** 整个主库基线；dir 取 migration、migration-mysql、migration-dm、migration-og、migration-oracle 或 migration-sqlserver */
	public static String main(String dir) {
		return read("db/" + dir + "/" + MAIN);
	}

	/** 主库基线里 sectionName 对应的逻辑段，不含段头标记 */
	public static String section(String dir, String sectionName) {
		String all = main(dir);
		Matcher m = MARK.matcher(all);
		int start = -1;
		while (m.find()) {
			if (start >= 0) {
				return all.substring(start, m.start());
			}
			if (m.group(1).equals(sectionName)) {
				start = m.end();
			}
		}
		if (start < 0) {
			throw new AssertionError("db/" + dir + "/" + MAIN + " 里没有「section: " + sectionName + "」这一段");
		}
		return all.substring(start);
	}

	private static String read(String path) {
		try (InputStream in = MigrationBaseline.class.getClassLoader().getResourceAsStream(path)) {
			if (in == null) {
				throw new AssertionError("classpath 上没有 " + path);
			}
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
}
