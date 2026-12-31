package com.mugsun.boot.ai.service;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.ai.AiConstants;
import com.mugsun.boot.ai.AiModuleService;
import com.mugsun.boot.ai.support.AiIds;
import com.mugsun.boot.ai.entity.AiModel;
import com.mugsun.boot.ai.mapper.AiModelMapper;
import com.mugsun.boot.ai.support.AiLlmClient;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.i18n.message.I18n;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Set;
import com.mugsun.boot.common.web.PageBounds;

@Service
public class AiModelBizService {

	private final AiModuleService moduleService;
	private final AiModelMapper modelMapper;
	private final AiLlmClient llmClient;
	private final com.mugsun.boot.ai.support.AiOutboundProperties outbound;

	public AiModelBizService(AiModuleService moduleService, AiModelMapper modelMapper, AiLlmClient llmClient,
							 com.mugsun.boot.ai.support.AiOutboundProperties outbound) {
		this.outbound = outbound;
		this.moduleService = moduleService;
		this.modelMapper = modelMapper;
		this.llmClient = llmClient;
	}

	private static final Set<String> TYPES = Set.of("chat", "embedding", "image", "audio");
	private static final Set<String> PROVIDERS = Set.of(
		"openai", "deepseek", "anthropic", "siliconflow", "volcengine", "ollama", "vllm",
		"qianfan", "zhipu", "qwen", "moonshot", "hunyuan", "minimax", "spark", "custom");
	/** 本地免密钥推理服务：新建时 apiKey 为空也自动探活激活 */
	private static final Set<String> KEYLESS_PROVIDERS = Set.of("ollama", "vllm");
	/** 各提供商官方 OpenAI 兼容默认接口地址；提交未填 baseUrl 时自动补齐，避免隐式回退 api.openai.com */
	private static final Map<String, String> DEFAULT_BASE_URLS = Map.ofEntries(
		Map.entry("deepseek", "https://api.deepseek.com/v1"),
		Map.entry("qwen", "https://dashscope.aliyuncs.com/compatible-mode/v1"),
		Map.entry("zhipu", "https://open.bigmodel.cn/api/paas/v4"),
		Map.entry("moonshot", "https://api.moonshot.cn/v1"),
		Map.entry("volcengine", "https://ark.cn-beijing.volces.com/api/v3"),
		Map.entry("siliconflow", "https://api.siliconflow.cn/v1"),
		Map.entry("qianfan", "https://qianfan.baidubce.com/v2"),
		Map.entry("hunyuan", "https://api.hunyuan.cloud.tencent.com/v1"),
		Map.entry("minimax", "https://api.minimaxi.com/v1"),
		Map.entry("spark", "https://spark-api-open.xf-yun.com/v1"),
		Map.entry("openai", "https://api.openai.com/v1"),
		Map.entry("ollama", "http://localhost:11434/v1"),
		Map.entry("vllm", "http://localhost:8000/v1")
	);
	private static final String TYPE_HINT = "类型请选择对话、向量、图像或音频";
	private static final String PROVIDER_HINT = "提供商请从列表里选一个";

	/** 按提供商编码取官方 OpenAI 兼容默认接口地址；无默认（如 custom）时返回 null */
	public static String defaultBaseUrl(String provider) {
		if (provider == null || provider.isBlank()) {
			return null;
		}
		return DEFAULT_BASE_URLS.get(provider.trim().toLowerCase(java.util.Locale.ROOT));
	}

	public Page<AiModel> page(long pageNum, long pageSize, String modelType, String name) {
		moduleService.requireEnabled();
		if (pageNum < 1) {
			throw new ServiceException("页码请从 1 开始");
		}
		if (pageSize < 1 || pageSize > 100) {
			throw new ServiceException("每页条数请在 1 到 100 之间");
		}
		QueryWrapper q = QueryWrapper.create().orderBy("id", false);
		if (modelType != null && !modelType.isBlank()) {
			String type = modelType.trim();
			if (!TYPES.contains(type)) {
				throw new ServiceException(TYPE_HINT);
			}
			q.eq("model_type", type);
		}
		if (name != null && !name.isBlank()) {
			q.like("model_name", AiIds.escapeLike(name.trim()));
		}
		Page<AiModel> page = modelMapper.paginate(PageBounds.num(pageNum), PageBounds.size(pageSize), q);
		page.getRecords().forEach(this::mask);
		return page;
	}

	public AiModel detail(Long id) {
		moduleService.requireEnabled();
		AiModel m = require(id);
		mask(m);
		return m;
	}

	public List<AiModel> listActive(String modelType) {
		moduleService.requireEnabled();
		QueryWrapper q = QueryWrapper.create()
			.eq("activate_flag", AiConstants.FLAG_YES)
			.orderBy("default_flag", false)
			.orderBy("id", false);
		if (modelType != null && !modelType.isBlank()) {
			q.eq("model_type", modelType.trim());
		}
		List<AiModel> list = modelMapper.selectListByQuery(q);
		list.forEach(this::mask);
		return list;
	}

	public AiModel submit(AiModel body) {
		moduleService.requireEnabled();
		if (body == null) {
			throw new ServiceException("请填写模型名称。用来在列表里区分");
		}
		String name = body.getModelName() == null ? "" : body.getModelName().trim();
		if (name.isEmpty()) {
			throw new ServiceException("请填写模型名称。用来在列表里区分");
		}
		if (name.length() > 64) {
			throw new ServiceException("模型名称请控制在 64 个字以内");
		}
		String type = body.getModelType() == null ? "" : body.getModelType().trim();
		if (!TYPES.contains(type)) {
			throw new ServiceException(TYPE_HINT);
		}
		String provider = body.getProvider() == null ? "" : body.getProvider().trim();
		if (!PROVIDERS.contains(provider)) {
			throw new ServiceException(PROVIDER_HINT);
		}
		String baseUrl = body.getBaseUrl() == null ? "" : body.getBaseUrl().trim();
		if (baseUrl.isEmpty()) {
			String preset = defaultBaseUrl(provider);
			if (preset != null) {
				baseUrl = preset;
			}
		}
		if (baseUrl.isEmpty()) {
			throw new ServiceException("请填写接口地址。需要以 http:// 或 https:// 开头");
		}
		if (baseUrl.length() > 255 || !(baseUrl.startsWith("http://") || baseUrl.startsWith("https://"))
			|| baseUrl.contains(" ") || baseUrl.contains("<")) {
			throw new ServiceException("接口地址需要以 http:// 或 https:// 开头，并且不要带空格");
		}
		try {
			outbound.guard(baseUrl);
		} catch (ServiceException e) {
			throw new ServiceException("接口地址不允许访问内网、元数据地址或非常用端口。内网自部署模型请让平台管理员把主机加入出站白名单");
		}
		String code = body.getModelCode() == null ? "" : body.getModelCode().trim();
		if (!code.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}")) {
			throw new ServiceException("模型标识请用字母或数字开头，只能包含字母、数字、点、下划线、短横线或冒号");
		}
		String remark = body.getRemark() == null ? null : body.getRemark().trim();
		if (remark != null && remark.length() > 255) {
			throw new ServiceException("备注请控制在 255 个字以内");
		}
		if ("embedding".equals(type)) {
			Integer dimensions = body.getDimensions();
			if (dimensions == null || dimensions < 1 || dimensions > 8192) {
				throw new ServiceException("向量维度请填 1 到 8192 之间的整数");
			}
		}
		body.setModelName(name);
		body.setModelType(type);
		body.setProvider(provider);
		body.setBaseUrl(baseUrl);
		body.setModelCode(code);
		body.setRemark(remark == null || remark.isEmpty() ? null : remark);
		requireUniqueName(name, body.getId());
		if (body.getId() == null) {
			body.sanitizeForInsert();
			body.setTenantId(TenantContext.current());
			if (body.getActivateFlag() == null) {
				body.setActivateFlag(AiConstants.FLAG_NO);
			}
			// 新建不认请求体里的默认标记：设默认只能走专门的设默认接口（要 ai:model:default 权限且会清同类型其他默认），
			// 否则只有保存权限的人能把自己的模型（探活通过后）顶成默认、把提示词引到自己的地址
			body.setDefaultFlag(AiConstants.FLAG_NO);
			body.setBuiltinFlag(AiConstants.FLAG_NO);
			if (body.getVisionFlag() == null) {
				body.setVisionFlag(AiConstants.FLAG_NO);
			}
			if (hasText(body.getApiKey()) || KEYLESS_PROVIDERS.contains(provider)) {
				boolean ok = llmClient.probe(body);
				body.setActivateFlag(ok ? AiConstants.FLAG_YES : AiConstants.FLAG_NO);
			} else {
				body.setActivateFlag(AiConstants.FLAG_NO);
			}
			modelMapper.insert(body);
			mask(body);
			return body;
		}
		AiModel db = require(body.getId());
		String keepApi = db.getApiKey();
		String keepSecret = db.getSecretKey();
		// 地址变了就不沿用库里的密钥：否则把地址改成自己的服务器，下面的探活和之后的调用会把原来的密钥带过去
		if (!baseUrl.equals(db.getBaseUrl() == null ? "" : db.getBaseUrl().trim())) {
			List<String> missing = new java.util.ArrayList<>();
			if (hasText(keepApi) && !hasText(body.getApiKey())) {
				missing.add("API Key");
			}
			if (hasText(keepSecret) && !hasText(body.getSecretKey())) {
				missing.add("Secret Key");
			}
			if (!missing.isEmpty()) {
				throw new ServiceException("接口地址改了，请同时重新填写 " + String.join(" 和 ", missing)
					+ "。保存过的密钥只用于原来的地址，不会带到新地址");
			}
		}
		body.sanitizeForUpdate();
		if (body.getApiKey() == null || body.getApiKey().isBlank()) {
			body.setApiKey(keepApi);
		}
		if (body.getSecretKey() == null || body.getSecretKey().isBlank()) {
			body.setSecretKey(keepSecret);
		}
		body.setTenantId(db.getTenantId());
		body.setBuiltinFlag(db.getBuiltinFlag());
		// 探活可能很慢，禁止把切换前的默认标记写回。转到另一类型时不能带走默认资格。
		boolean sameType = java.util.Objects.equals(db.getModelType(), body.getModelType());
		body.setDefaultFlag(sameType ? null : AiConstants.FLAG_NO);
		boolean ok = llmClient.probe(body);
		body.setActivateFlag(ok ? AiConstants.FLAG_YES : AiConstants.FLAG_NO);
		// 探活期间若已换类型，旧判断不能再用于写回。类型和默认资格须在同一条 SQL 内变更。
		if (modelMapper.updateByQuery(body, defaultScope(db).eq("id", db.getId())) != 1) {
			throw new ServiceException("模型已变更或被删除，请刷新后重试");
		}
		if (sameType) {
			body.setDefaultFlag(require(db.getId()).getDefaultFlag());
		}
		mask(body);
		return body;
	}

	private static boolean hasText(String s) {
		return s != null && !s.isBlank();
	}

	public List<AiModel> remove(List<Long> ids) {
		moduleService.requireEnabled();
		if (ids == null || ids.isEmpty()) {
			throw new ServiceException("请先选择要删除的模型");
		}
		AiIds.requireBatchLimit(ids);
		List<AiModel> rows = new java.util.ArrayList<>();
		for (Long id : ids) {
			if (id == null) {
				throw new ServiceException("模型编号请填写数字，可以从列表里复制");
			}
			AiModel m = require(id);
			if (Integer.valueOf(AiConstants.FLAG_YES).equals(m.getBuiltinFlag())) {
				throw new ServiceException("内置模型不能删除。可以改配置，或另外添加一个模型");
			}
			rows.add(m);
		}
		for (AiModel row : rows) {
			modelMapper.deleteById(row.getId());
		}
		return rows;
	}

	@Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
	public void setDefault(Long id) {
		moduleService.requireEnabled();
		if (id == null) {
			throw new ServiceException("请先在列表里选择要设为默认的模型");
		}
		AiModel m = require(id);
		if (!Integer.valueOf(AiConstants.FLAG_YES).equals(m.getActivateFlag())) {
			throw new ServiceException("这个模型还没激活。请先测试通过后再设为默认");
		}
		// 清零覆盖整个候选范围，UPDATE 持有行锁至提交；即使尚无默认项，两次切换也争用同一组行。
		AiModel patch = new AiModel();
		patch.setDefaultFlag(AiConstants.FLAG_NO);
		modelMapper.updateByQuery(patch, defaultScope(m));
		patch.setDefaultFlag(AiConstants.FLAG_YES);
		if (modelMapper.updateByQuery(patch, defaultScope(m).eq("id", id)
				.eq("activate_flag", AiConstants.FLAG_YES)) != 1) {
			throw new ServiceException(AiConstants.MSG_MODEL_MISSING);
		}
	}

	private static QueryWrapper defaultScope(AiModel model) {
		QueryWrapper scope = QueryWrapper.create().eq("model_type", model.getModelType());
		return model.getTenantId() == null ? scope.isNull("tenant_id") : scope.eq("tenant_id", model.getTenantId());
	}

	public Map<String, Object> test(Long id) {
		moduleService.requireEnabled();
		if (id == null) {
			throw new ServiceException("请先在列表里选择要测试的模型");
		}
		AiModel m = require(id);
		long started = System.nanoTime();
		boolean ok;
		try {
			ok = llmClient.probe(m);
		} catch (RuntimeException ignored) {
			// 异常可能含请求头或完整 URL，统一使用本地失败提示。
			ok = false;
		}
		Map<String, Object> resp = new java.util.HashMap<>();
		resp.put("ok", ok);
		resp.put("message", ok ? I18n.translate("已连通。这个模型可以设为默认")
			: I18n.translate("这次没有连上。请检查地址和密钥后再试"));
		AiConnectivity.complete(resp, started, m.getProvider(),
			m.getModelName() == null || m.getModelName().isBlank() ? m.getModelCode() : m.getModelName());

		// 探活完成时只回写激活状态，避免覆盖期间的配置或默认项切换。
		AiModel patch = new AiModel();
		patch.setId(id);
		patch.setActivateFlag(ok ? AiConstants.FLAG_YES : AiConstants.FLAG_NO);
		modelMapper.update(patch);
		resp.put("activateFlag", patch.getActivateFlag());
		return resp;
	}

	private void requireUniqueName(String name, Long excludeId) {
		QueryWrapper q = QueryWrapper.create().eq("model_name", name);
		if (excludeId != null) {
			q.ne("id", excludeId);
		}
		if (modelMapper.selectCountByQuery(q) > 0) {
			throw new ServiceException(I18n.get("已经有叫「{0}」的模型。请换一个名称，或打开原来那个", name));
		}
	}

	/** 内部取默认 chat 模型（含密钥，不脱敏） */
	public AiModel requireDefaultChat() {
		moduleService.requireEnabled();
		AiModel m = modelMapper.selectOneByQuery(QueryWrapper.create()
			.eq("model_type", AiConstants.MODEL_TYPE_CHAT)
			.eq("activate_flag", AiConstants.FLAG_YES)
			.eq("default_flag", AiConstants.FLAG_YES)
			.limit(1));
		if (m == null) {
			m = modelMapper.selectOneByQuery(QueryWrapper.create()
				.eq("model_type", AiConstants.MODEL_TYPE_CHAT)
				.eq("activate_flag", AiConstants.FLAG_YES)
				.orderBy("id", false)
				.limit(1));
		}
		if (m == null) {
			throw new ServiceException("请先配置并激活默认对话模型");
		}
		return m;
	}

	/** 内部取默认 embedding 模型（含密钥） */
	public AiModel requireDefaultEmbedding() {
		moduleService.requireEnabled();
		AiModel m = modelMapper.selectOneByQuery(QueryWrapper.create()
			.eq("model_type", AiConstants.MODEL_TYPE_EMBEDDING)
			.eq("activate_flag", AiConstants.FLAG_YES)
			.eq("default_flag", AiConstants.FLAG_YES)
			.limit(1));
		if (m == null) {
			m = modelMapper.selectOneByQuery(QueryWrapper.create()
				.eq("model_type", AiConstants.MODEL_TYPE_EMBEDDING)
				.eq("activate_flag", AiConstants.FLAG_YES)
				.orderBy("id", false)
				.limit(1));
		}
		if (m == null) {
			throw new ServiceException("请先配置并激活默认向量模型");
		}
		return m;
	}

	/**
	 * 内部按名称取已激活的模型（含密钥）。先按「模型名称」找；没有再按「模型标识」找，标识可能有几条，
	 * 这时取默认的那条，都不是默认就取最后配的那条。
	 */
	public AiModel requireActiveByName(String modelType, String name) {
		moduleService.requireEnabled();
		String key = name == null ? "" : name.trim();
		AiModel m = null;
		if (!key.isEmpty()) {
			m = modelMapper.selectOneByQuery(QueryWrapper.create()
				.eq("model_type", modelType)
				.eq("activate_flag", AiConstants.FLAG_YES)
				.eq("model_name", key)
				.limit(1));
			if (m == null) {
				m = modelMapper.selectOneByQuery(QueryWrapper.create()
					.eq("model_type", modelType)
					.eq("activate_flag", AiConstants.FLAG_YES)
					.eq("model_code", key)
					.orderBy("default_flag", false)
					.orderBy("id", false)
					.limit(1));
			}
		}
		if (m == null) {
			throw new ServiceException(I18n.get("没有找到已激活的模型「{0}」。请在大模型配置里核对名称", key));
		}
		return m;
	}

	public AiModel requireRaw(Long id) {
		return require(id);
	}

	private AiModel require(Long id) {
		AiModel m = modelMapper.selectOneById(id);
		if (m == null) {
			throw new ServiceException(AiConstants.MSG_MODEL_MISSING);
		}
		return m;
	}

	private void mask(AiModel m) {
		if (m == null) {
			return;
		}
		m.setApiKey(null);
		m.setSecretKey(null);
	}
}
