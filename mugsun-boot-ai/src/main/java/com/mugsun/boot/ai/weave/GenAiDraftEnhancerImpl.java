package com.mugsun.boot.ai.weave;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.mugsun.boot.ai.entity.AiModel;
import com.mugsun.boot.ai.service.AiModelBizService;
import com.mugsun.boot.ai.support.AiLlmClient;
import com.mugsun.boot.gen.GenAiDraftEnhancer;
import com.mugsun.boot.gen.GenNaming;
import com.mugsun.boot.gen.dto.GenDraftColumn;
import com.mugsun.boot.gen.dto.GenDraftTable;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * LLM 增强建表 draft：产出结构化候选或可给规则解析器消费的英文描述；失败返回 empty 回落规则。
 */
@Component
public class GenAiDraftEnhancerImpl implements GenAiDraftEnhancer {

	private static final String SYSTEM = """
		你是低代码建表助手。根据用户自然语言输出 JSON（不要 markdown）：
		{"tableName":"英文蛇形表名","tableComment":"中文表注释","columns":[{"name":"英文列名","comment":"中文","javaType":"String|Integer|Long|BigDecimal|LocalDateTime|LocalDate","htmlType":"input|textarea|number|datetime|switch|select"}]}
		表名/列名须匹配 ^[a-z][a-z0-9_]{0,62}$，不要系统前缀 sys_/gen_/flyway_/flow_/quartz_/act_。
		""";

	private final AiModelBizService modelBizService;
	private final AiLlmClient llmClient;
	private final ObjectMapper objectMapper;

	public GenAiDraftEnhancerImpl(AiModelBizService modelBizService, AiLlmClient llmClient,
								  ObjectMapper objectMapper) {
		this.modelBizService = modelBizService;
		this.llmClient = llmClient;
		this.objectMapper = objectMapper;
	}

	@Override
	public Optional<String> enhanceDescription(String naturalLanguage) {
		try {
			Optional<Map<String, Object>> c = draftCandidate(naturalLanguage);
			if (c.isEmpty()) {
				return Optional.empty();
			}
			GenDraftTable table = (GenDraftTable) c.get().get("table");
			@SuppressWarnings("unchecked")
			List<GenDraftColumn> columns = (List<GenDraftColumn>) c.get().get("columns");
			StringBuilder sb = new StringBuilder();
			sb.append(table.tableName()).append(' ').append(nullToEmpty(table.tableComment()));
			for (GenDraftColumn col : columns) {
				if ("id".equals(col.columnName()) || "create_time".equals(col.columnName())
					|| "update_time".equals(col.columnName()) || "is_deleted".equals(col.columnName())) {
					continue;
				}
				sb.append("；").append(col.columnName()).append(' ')
					.append(nullToEmpty(col.columnComment())).append(' ')
					.append(typeHint(col.javaType()));
			}
			return Optional.of(sb.toString());
		} catch (Exception e) {
			return Optional.empty();
		}
	}

	@Override
	public Optional<Map<String, Object>> draftCandidate(String naturalLanguage) {
		try {
			AiModel model = modelBizService.requireDefaultChat();
			String raw = llmClient.chat(model, List.of(
				Map.of("role", "system", "content", SYSTEM),
				Map.of("role", "user", "content", naturalLanguage)
			), 2048);
			String json = extractJson(raw);
			JsonNode root = objectMapper.readTree(json);
			String tableName = root.path("tableName").asText("").trim().toLowerCase();
			if (!GenNaming.isIdentifier(tableName) || isProtectedTable(tableName)) {
				return Optional.empty();
			}
			String tableComment = root.path("tableComment").asText(tableName);
			String stripped = GenNaming.stripPrefix(tableName, "");
			GenDraftTable table = new GenDraftTable(
				tableName,
				tableComment,
				GenNaming.toCamel(stripped, true),
				GenNaming.toBusinessName(stripped),
				"system",
				tableComment,
				"mugsun",
				"com.mugsun.boot",
				"zip",
				"crud"
			);

			List<GenDraftColumn> columns = new ArrayList<>();
			int sort = 1;
			columns.add(audit("id", "主键", "Long", "input", 1, 0, 0, sort++));
			JsonNode arr = root.path("columns");
			if (arr.isArray()) {
				for (JsonNode n : arr) {
					String name = n.path("name").asText("").trim().toLowerCase();
					if (!GenNaming.isIdentifier(name) || "id".equals(name)) {
						continue;
					}
					String javaType = n.path("javaType").asText("String");
					// 模型给的类型不是单个简单类型名（含空格/分号等注入文本）时回落 String，
					// 不把模型原话带进源码类型位。权威名单校验在保存层（GenMetaService），这里只做形状兜底，
					// 不引用系统服务的类（微服务拆分后 ai 服务拿不到它）
					if (!javaType.matches("[A-Z][A-Za-z0-9]*(\\[\\])?")) {
						javaType = "String";
					}
					String htmlType = n.path("htmlType").asText("input");
					columns.add(field(name, n.path("comment").asText(name), javaType, htmlType, sort++));
				}
			}
			if (columns.size() <= 1) {
				return Optional.empty();
			}
			columns.add(audit("create_time", "创建时间", "LocalDateTime", "datetime", 0, 1, 0, sort++));
			columns.add(audit("update_time", "更新时间", "LocalDateTime", "datetime", 0, 0, 0, sort++));
			columns.add(audit("is_deleted", "逻辑删除", "Integer", "switch", 0, 0, 0, sort++));

			Map<String, Object> candidate = new LinkedHashMap<>();
			candidate.put("table", table);
			candidate.put("columns", columns);
			return Optional.of(candidate);
		} catch (Exception e) {
			return Optional.empty();
		}
	}

	private static GenDraftColumn field(String name, String comment, String javaType, String htmlType, int sort) {
		return new GenDraftColumn(
			name, comment, javaType, GenNaming.toCamel(name, false), htmlType,
			0, 0, 0, 1, 1, 1, 0, "String".equals(javaType) ? "LIKE" : "EQ", null, sort
		);
	}

	private static GenDraftColumn audit(String name, String comment, String javaType, String htmlType,
										int pk, int list, int edit, int sort) {
		return new GenDraftColumn(
			name, comment, javaType, GenNaming.toCamel(name, false), htmlType,
			pk, 0, pk, 0, edit, list, 0, "EQ", null, sort
		);
	}

	private static String extractJson(String raw) {
		if (raw == null) {
			return "{}";
		}
		String s = raw.trim();
		int a = s.indexOf('{');
		int b = s.lastIndexOf('}');
		if (a >= 0 && b > a) {
			return s.substring(a, b + 1);
		}
		return s;
	}

	private static String typeHint(String javaType) {
		if (javaType == null) {
			return "文本";
		}
		return switch (javaType) {
			case "Integer", "Long" -> "整数";
			case "BigDecimal" -> "金额";
			case "LocalDateTime" -> "日期时间";
			case "LocalDate" -> "日期";
			default -> "文本";
		};
	}

	private static String nullToEmpty(String s) {
		return s == null ? "" : s;
	}

	private static boolean isProtectedTable(String tableName) {
		String n = tableName.toLowerCase(java.util.Locale.ROOT);
		return n.startsWith("sys_") || n.startsWith("gen_") || n.startsWith("flyway_")
			|| n.startsWith("flow_") || n.startsWith("qrtz_") || n.startsWith("act_")
			|| n.startsWith("biz_") || n.startsWith("help_") || n.startsWith("viz_")
			|| n.startsWith("ai_") || n.startsWith("gis_") || n.startsWith("track_");
	}
}
