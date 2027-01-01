package com.mugsun.boot.ai.controller;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import com.mugsun.boot.ai.AiConstants;
import cn.hutool.core.util.IdUtil;
import com.mugsun.boot.ai.entity.AiModel;
import com.mugsun.boot.ai.entity.AiSecret;
import com.mugsun.boot.ai.service.AiSettlementService;
import com.mugsun.boot.ai.service.AiUsage;
import com.mugsun.boot.ai.service.AiModelBizService;
import com.mugsun.boot.ai.service.AiQuotaBizService;
import com.mugsun.boot.ai.service.AiSecretBizService;
import com.mugsun.boot.ai.support.AiLlmClient;
import com.mugsun.boot.ai.support.OpenApiGate;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.tool.exception.ServiceException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * OpenAI 兼容对外接口：Bearer sk- 鉴权，不走 Sa-Token 登录；含 IP/速率/配额/账单审计。
 */
@RestController
@RequestMapping("/v1")
public class AiOpenApiController {

	private static final Logger log = LoggerFactory.getLogger(AiOpenApiController.class);

	private final AiSecretBizService secretBizService;
	private final AiModelBizService modelBizService;
	private final AiQuotaBizService quotaBizService;
	private final AiSettlementService settlement;
	private final AiLlmClient llmClient;
	private final ObjectMapper objectMapper;
	private final OpenApiGate gate;

	public AiOpenApiController(AiSecretBizService secretBizService, AiModelBizService modelBizService,
							   AiQuotaBizService quotaBizService, AiSettlementService settlement,
							   AiLlmClient llmClient, ObjectMapper objectMapper, OpenApiGate gate) {
		this.gate = gate;
		this.secretBizService = secretBizService;
		this.modelBizService = modelBizService;
		this.quotaBizService = quotaBizService;
		this.settlement = settlement;
		this.llmClient = llmClient;
		this.objectMapper = objectMapper;
	}

	@PostMapping(value = "/chat/completions", produces = MediaType.APPLICATION_JSON_VALUE)
	public Map<String, Object> chatCompletions(HttpServletRequest request, @RequestBody String raw) throws Exception {
		AiSecret secret = secretBizService.authenticate(request.getHeader("Authorization"));
		return TenantContext.execute(secret.getTenantId(), () -> {
			try {
				gate.checkIpAndRate(secret, request);
				quotaBizService.assertWithinQuota(secret.getTenantId(), 0);

				JsonNode root;
				try {
					root = objectMapper.readTree(raw);
				} catch (Exception e) {
					throw new ServiceException("请求体不是合法的 JSON");
				}
				if (root == null || !root.isObject()) {
					throw new ServiceException("请求体必须是一个 JSON 对象");
				}
				boolean stream = root.path("stream").asBoolean(false);
				if (stream) {
					throw new ServiceException("OpenAPI 流式请改用管理端 SSE；本端点当前返回同步补全");
				}
				String modelCode = root.path("model").asText("");
				AiModel model = resolveModel(modelCode);
				JsonNode msgsNode = root.path("messages");
				if (!msgsNode.isArray() || msgsNode.isEmpty()) {
					throw new ServiceException("请提供非空的 messages 数组");
				}
				List<Map<String, String>> messages = new ArrayList<>();
				for (JsonNode n : msgsNode) {
					if (n != null && n.isObject()) {
						messages.add(Map.of(
							"role", n.path("role").asText("user"),
							"content", n.path("content").asText("")));
					}
				}
				if (messages.isEmpty()) {
					throw new ServiceException("请提供有效的对话消息");
				}
				int maxTokens = Math.min(Math.max(root.path("max_tokens").asInt(1024), 1), 32768);
				String rid = IdUtil.fastSimpleUUID();
				String tid = secret.getTenantId();
				AiUsage estimate = AiUsage.estimate(model, messages, maxTokens);
				quotaBizService.reserve(tid, rid, estimate.total(), estimate.amount());
				JsonNode response;
				try {
					response = llmClient.reservedChat(model, messages, maxTokens);
				} catch (RuntimeException e) {
					quotaBizService.release(tid, rid);
					throw e;
				}
				String content = response.path("choices").path(0).path("message").path("content").asText("");
				JsonNode reported = response.path("usage");
				AiUsage actual = estimate.actual(model, new int[]{reported.path("prompt_tokens").asInt(0),
					reported.path("completion_tokens").asInt(0), reported.path("total_tokens").asInt(0)}, content.length());
				var bill = actual.bill(tid, rid, model, AiConstants.SOURCE_OPENAPI);
				bill.setIp(OpenApiGate.clientIp(request));
				AiSettlementService.settleOrDefer(settlement, quotaBizService, bill, null, 0);

				ObjectNode resp = objectMapper.createObjectNode();
				resp.put("id", "chatcmpl-" + rid);
				resp.put("object", "chat.completion");
				resp.put("model", model.getModelCode() != null ? model.getModelCode() : model.getModelName());
				ArrayNode choices = resp.putArray("choices");
				ObjectNode choice = choices.addObject();
				choice.put("index", 0);
				ObjectNode msg = choice.putObject("message");
				msg.put("role", "assistant");
				msg.put("content", content);
				choice.put("finish_reason", "stop");
				ObjectNode usage = resp.putObject("usage");
				usage.put("prompt_tokens", actual.prompt());
				usage.put("completion_tokens", actual.completion());
				usage.put("total_tokens", actual.total());
				return objectMapper.convertValue(resp, Map.class);
			} catch (ServiceException e) {
				throw e;
			} catch (Exception e) {
				log.warn("OpenAPI 调用失败 tenantId={}", secret.getTenantId(), e);
				throw new ServiceException(I18n.get("OpenAPI 调用失败，请稍后重试"));
			}
		});
	}

	@GetMapping("/models")
	public Map<String, Object> models(HttpServletRequest request) {
		AiSecret secret = secretBizService.authenticate(request.getHeader("Authorization"));
		return TenantContext.execute(secret.getTenantId(), () -> {
			gate.checkIpAndRate(secret, request);
			List<AiModel> list = modelBizService.listActive("chat");
			ObjectNode resp = objectMapper.createObjectNode();
			resp.put("object", "list");
			ArrayNode data = resp.putArray("data");
			for (AiModel m : list) {
				ObjectNode item = data.addObject();
				item.put("id", m.getModelCode() != null ? m.getModelCode() : m.getModelName());
				item.put("object", "model");
				item.put("owned_by", m.getProvider() != null ? m.getProvider() : "mugsun");
			}
			return objectMapper.convertValue(resp, Map.class);
		});
	}

	private AiModel resolveModel(String modelCode) {
		if (modelCode != null && !modelCode.isBlank()) {
			List<AiModel> list = modelBizService.listActive("chat");
			for (AiModel m : list) {
				String id = m.getModelCode() != null ? m.getModelCode() : m.getModelName();
				if (modelCode.equals(id) || modelCode.equals(String.valueOf(m.getId()))) {
					return modelBizService.requireRaw(m.getId());
				}
			}
		}
		return modelBizService.requireDefaultChat();
	}
}
