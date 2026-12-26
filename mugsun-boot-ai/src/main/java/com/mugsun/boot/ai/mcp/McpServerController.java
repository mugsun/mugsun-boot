package com.mugsun.boot.ai.mcp;

import com.mugsun.boot.ai.AiConstants;
import com.mugsun.boot.ai.AiModuleService;
import com.mugsun.boot.ai.entity.AiMcpTool;
import com.mugsun.boot.ai.mapper.AiMcpToolMapper;
import com.mugsun.boot.ai.service.AiMcpBizService;
import com.mugsun.boot.common.web.ClientIpResolver;
import com.mugsun.boot.log.spi.OperLogEntry;
import com.mugsun.boot.log.spi.OperLogSink;
import com.mybatisflex.core.query.QueryWrapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 鉴权双向 MCP Server（Streamable-HTTP JSON-RPC 2.0，{@code POST /api/mcp}）：
 * <ul>
 *   <li>前置 {@link McpAuthFilter} 强制校验 API Key / OAuth2 Bearer（须持 {@code ai:mcp:invoke}）+ 租户隔离 + Bucket4j 限流；</li>
 *   <li>仅暴露当前租户下已启用（{@code status=1}）的 {@link AiMcpTool}，绝不泄露密钥/环境变量与跨租户/停用工具；</li>
 *   <li>每次 {@code tools/call} 均通过 {@link OperLogSink} 写入等保审计链，远程工具经 {@link AiMcpBizService#invoke} 过 SSRF 校验。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/mcp")
public class McpServerController {

	public static final String PROTOCOL_VERSION = "2025-03-26";

	private final AiModuleService aiModuleService;
	private final AiMcpToolMapper mcpToolMapper;
	private final AiMcpBizService mcpBizService;
	private final OperLogSink operLogSink;
	private final ObjectMapper objectMapper;

	public McpServerController(AiModuleService aiModuleService,
							   AiMcpToolMapper mcpToolMapper,
							   AiMcpBizService mcpBizService,
							   OperLogSink operLogSink,
							   ObjectMapper objectMapper) {
		this.aiModuleService = aiModuleService;
		this.mcpToolMapper = mcpToolMapper;
		this.mcpBizService = mcpBizService;
		this.operLogSink = operLogSink;
		this.objectMapper = objectMapper;
	}

	@PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
	public ResponseEntity<Map<String, Object>> handle(@RequestBody(required = false) JsonNode payload,
													  HttpServletRequest request) {
		if (aiModuleService != null && !aiModuleService.isEnabled()) {
			return ResponseEntity.status(HttpStatus.NOT_FOUND)
				.body(rpcError(null, -32004, "AI module disabled"));
		}
		Object attr = request.getAttribute(McpPrincipal.ATTR);
		if (!(attr instanceof McpPrincipal principal)) {
			return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
				.body(rpcError(null, -32001, "Authentication required"));
		}
		if (payload == null || !payload.isObject()) {
			return ResponseEntity.badRequest()
				.body(rpcError(null, -32600, "Invalid JSON-RPC request"));
		}
		Object id = extractId(payload.get("id"));
		String method = payload.path("method").asText("");
		if (method.isBlank()) {
			return ResponseEntity.badRequest()
				.body(rpcError(id, -32600, "Missing JSON-RPC method"));
		}
		return switch (method) {
			case "initialize" -> ResponseEntity.ok(rpcResult(id, handleInitialize()));
			case "ping" -> ResponseEntity.ok(rpcResult(id, Map.of()));
			case "tools/list" -> ResponseEntity.ok(rpcResult(id, handleToolsList(principal)));
			case "tools/call" -> handleToolsCall(id, payload.path("params"), principal, request);
			default -> ResponseEntity.ok(rpcError(id, -32601, "Method not found: " + method));
		};
	}

	private Map<String, Object> handleInitialize() {
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("protocolVersion", PROTOCOL_VERSION);
		result.put("serverInfo", Map.of("name", "mugsun-boot-mcp", "version", "1.0.0"));
		result.put("capabilities", Map.of("tools", Map.of("listChanged", false)));
		return result;
	}

	private Map<String, Object> handleToolsList(McpPrincipal principal) {
		List<AiMcpTool> rows = mcpToolMapper.selectListByQuery(QueryWrapper.create()
			.eq("tenant_id", principal.tenantId())
			.eq("status", AiConstants.STATUS_ENABLE)
			.orderBy("id", false));
		List<Map<String, Object>> tools = new ArrayList<>();
		if (rows != null) {
			for (AiMcpTool row : rows) {
				if (row == null || !Integer.valueOf(AiConstants.STATUS_ENABLE).equals(row.getStatus())) {
					continue;
				}
				if (!principal.tenantId().equals(row.getTenantId())) {
					continue;
				}
				Map<String, Object> item = new LinkedHashMap<>();
				item.put("name", row.getName());
				item.put("description", row.getDescription() == null ? "" : row.getDescription());
				item.put("inputSchema", Map.of("type", "object", "properties", Map.of()));
				tools.add(item);
			}
		}
		return Map.of("tools", tools);
	}

	@SuppressWarnings("unchecked")
	private ResponseEntity<Map<String, Object>> handleToolsCall(Object id, JsonNode params,
																McpPrincipal principal,
																HttpServletRequest request) {
		long start = System.currentTimeMillis();
		String toolName = params == null ? "" : params.path("name").asText("").trim();
		if (toolName.isEmpty()) {
			return ResponseEntity.badRequest().body(rpcError(id, -32602, "Missing params.name"));
		}
		AiMcpTool tool = mcpToolMapper.selectOneByQuery(QueryWrapper.create()
			.eq("tenant_id", principal.tenantId())
			.eq("name", toolName));
		if (tool == null) {
			audit(principal, request, toolName, false, "Tool not found", start);
			return ResponseEntity.status(HttpStatus.NOT_FOUND)
				.body(rpcError(id, -32004, "Tool not found: " + toolName));
		}
		if (!principal.tenantId().equals(tool.getTenantId())) {
			audit(principal, request, toolName, false, "Cross-tenant tool access denied", start);
			return ResponseEntity.status(HttpStatus.FORBIDDEN)
				.body(rpcError(id, -32003, "Cross-tenant access denied"));
		}
		if (!Integer.valueOf(AiConstants.STATUS_ENABLE).equals(tool.getStatus())) {
			audit(principal, request, toolName, false, "Tool disabled", start);
			return ResponseEntity.status(HttpStatus.NOT_FOUND)
				.body(rpcError(id, -32004, "Tool disabled: " + toolName));
		}
		Map<String, Object> arguments = Map.of();
		JsonNode argsNode = params.get("arguments");
		if (argsNode != null && argsNode.isObject()) {
			arguments = objectMapper.convertValue(argsNode, Map.class);
		}
		Map<String, Object> invokeResult = mcpBizService.invoke(tool.getId(), toolName, arguments);
		boolean ok = Boolean.TRUE.equals(invokeResult.get("ok"));
		audit(principal, request, toolName, ok, ok ? null : String.valueOf(invokeResult.get("error")), start);
		String textPayload = objectMapper.writeValueAsString(invokeResult);
		Map<String, Object> contentItem = Map.of("type", "text", "text", textPayload);
		Map<String, Object> mcpResult = new LinkedHashMap<>();
		mcpResult.put("content", List.of(contentItem));
		mcpResult.put("isError", !ok);
		return ResponseEntity.ok(rpcResult(id, mcpResult));
	}

	private void audit(McpPrincipal principal, HttpServletRequest request, String toolName,
					   boolean ok, String errorMsg, long startMs) {
		if (operLogSink == null) {
			return;
		}
		long duration = Math.max(0L, System.currentTimeMillis() - startMs);
		String ip = request == null ? "-" : ClientIpResolver.clientIp(request);
		operLogSink.saveAsync(new OperLogEntry(
			"MCP 工具调用",
			McpServerController.class.getName() + "#toolsCall",
			"POST",
			"/api/mcp",
			"{\"tool\":\"" + toolName.replace("\"", "'") + "\",\"tenant\":\"" + principal.tenantId() + "\"}",
			principal.principalId(),
			ip,
			ok ? 1 : 0,
			errorMsg,
			duration));
	}

	private static Object extractId(JsonNode idNode) {
		if (idNode == null || idNode.isNull() || idNode.isMissingNode()) {
			return null;
		}
		if (idNode.isNumber()) {
			return idNode.asLong();
		}
		return idNode.asText();
	}

	private static Map<String, Object> rpcResult(Object id, Object result) {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("jsonrpc", "2.0");
		body.put("id", id);
		body.put("result", result);
		return body;
	}

	private static Map<String, Object> rpcError(Object id, int code, String message) {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("jsonrpc", "2.0");
		body.put("id", id);
		body.put("error", Map.of("code", code, "message", message));
		return body;
	}
}
