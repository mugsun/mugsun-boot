package com.mugsun.boot.ai.support;

import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** 导出接口写 CSV，给前端的下载工具当附件用。 */
public final class AiCsv {

	private AiCsv() {
	}

	public static void write(HttpServletResponse response, String filename, String header, List<String> rows)
		throws IOException {
		String cleanName = (filename == null || filename.isBlank() ? "export.csv" : filename)
			.replaceAll("[\\r\\n\"\\\\]", "_");
		String asciiFallback = cleanName.replaceAll("[^\\x20-\\x7E]", "_");
		if (asciiFallback.isBlank()) {
			asciiFallback = "export.csv";
		}
		String encoded = java.net.URLEncoder.encode(cleanName, StandardCharsets.UTF_8).replace("+", "%20");
		response.setCharacterEncoding(StandardCharsets.UTF_8.name());
		response.setContentType("text/csv;charset=UTF-8");
		response.setHeader("Content-Disposition",
			"attachment; filename=\"" + asciiFallback + "\"; filename*=UTF-8''" + encoded);
		var out = response.getOutputStream();
		out.write(new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF});
		out.write((header + "\n").getBytes(StandardCharsets.UTF_8));
		for (String row : rows) {
			out.write((row + "\n").getBytes(StandardCharsets.UTF_8));
		}
	}

	public static String cell(Object value) {
		String text = value == null ? "" : String.valueOf(value);
		// 防 CSV 公式注入：以 =,+,-,@（或前导空白后接这些）开头的单元格在电子表格里
		// 会被当作公式执行，会话标题等用户可控文本直接导出——加单引号文本前缀 neutralization
		String stripped = text.stripLeading();
		if (!stripped.isEmpty() && "=+-@".indexOf(stripped.charAt(0)) >= 0) {
			text = "'" + text;
		}
		if (text.contains(",") || text.contains("\"") || text.contains("\n")) {
			return "\"" + text.replace("\"", "\"\"") + "\"";
		}
		return text;
	}
}
