package com.mugsun.boot.ai.service;

import com.mugsun.boot.ai.AiConstants;
import com.mugsun.boot.ai.AiModuleService;
import com.mugsun.boot.ai.entity.AiQuota;
import com.mugsun.boot.ai.mapper.AiQuotaMapper;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

@Service
public class AiQuotaBizService {

	private final AiModuleService moduleService;
	private final AiQuotaMapper mapper;

	public AiQuotaBizService(AiModuleService moduleService, AiQuotaMapper mapper) {
		this.moduleService = moduleService;
		this.mapper = mapper;
	}

	public Page<AiQuota> page(long pageNum, long pageSize) {
		moduleService.requireEnabled();
		return mapper.paginate(pageNum, pageSize, QueryWrapper.create().orderBy("id", false));
	}

	public AiQuota submit(AiQuota body) {
		moduleService.requireEnabled();
		if (body.getPeriod() == null || body.getPeriod().isBlank()) {
			body.setPeriod("month");
		}
		if (body.getId() == null) {
			body.sanitizeForInsert();
			body.setTenantId(TenantContext.current());
			if (body.getStatus() == null) {
				body.setStatus(AiConstants.STATUS_ENABLE);
			}
			mapper.insert(body);
		} else {
			body.sanitizeForUpdate();
			mapper.update(body);
		}
		return body;
	}

	public List<Map<String, Object>> trend() {
		moduleService.requireEnabled();
		List<AiQuota> list = mapper.selectListByQuery(QueryWrapper.create().orderBy("id", false).limit(12));
		return list.stream().map(q -> Map.<String, Object>of(
			"period", q.getPeriod() == null ? "" : q.getPeriod(),
			"usedTokens", q.getUsedTokens() == null ? 0 : q.getUsedTokens(),
			"tokenLimit", q.getTokenLimit() == null ? 0 : q.getTokenLimit()
		)).toList();
	}

	/**
	 * OpenAPI / 对话前配额闸门：超限且 overAction=reject 时拒绝；warn 仅放行。
	 */
	public void assertWithinQuota(String tenantId, long estimateTokens) {
		moduleService.requireEnabled();
		String tid = tenantId == null || tenantId.isBlank() ? TenantContext.current() : tenantId;
		List<AiQuota> list = mapper.selectListByQuery(
			QueryWrapper.create().eq("tenant_id", tid).eq("status", AiConstants.STATUS_ENABLE).orderBy("id", false).limit(1));
		if (list.isEmpty()) {
			return;
		}
		AiQuota q = list.get(0);
		String action = q.getOverAction() == null ? "reject" : q.getOverAction();
		boolean reject = "reject".equalsIgnoreCase(action) || "block".equalsIgnoreCase(action);
		long used = q.getUsedTokens() == null ? 0 : q.getUsedTokens();
		long limit = q.getTokenLimit() == null ? 0 : q.getTokenLimit();
		if (reject && limit > 0 && used + estimateTokens > limit) {
			throw new ServiceException(AiConstants.MSG_QUOTA_EXCEEDED);
		}
		// 金额闸门：已用金额达到金额上限且动作是拒绝时同样拦（此前 amountLimit 只落库、闸门从不读）
		if (reject && q.getAmountLimit() != null && q.getAmountLimit().signum() > 0
			&& q.getUsedAmount() != null && q.getUsedAmount().compareTo(q.getAmountLimit()) >= 0) {
			throw new ServiceException(AiConstants.MSG_QUOTA_EXCEEDED);
		}
	}

	public void consume(String tenantId, long tokens) {
		consume(tenantId, tokens, null);
	}

	/** 调用成功后把实际消耗记进配额（token 与金额一起记，金额闸门才有已用数可比） */
	public void consume(String tenantId, long tokens, java.math.BigDecimal amount) {
		if (tokens <= 0 && (amount == null || amount.signum() == 0)) {
			return;
		}
		String tid = tenantId == null || tenantId.isBlank() ? TenantContext.current() : tenantId;
		List<AiQuota> list = mapper.selectListByQuery(
			QueryWrapper.create().eq("tenant_id", tid).eq("status", AiConstants.STATUS_ENABLE).orderBy("id", false).limit(1));
		if (list.isEmpty()) {
			return;
		}
		AiQuota q = list.get(0);
		q.setUsedTokens((q.getUsedTokens() == null ? 0 : q.getUsedTokens()) + tokens);
		if (amount != null) {
			q.setUsedAmount((q.getUsedAmount() == null ? java.math.BigDecimal.ZERO : q.getUsedAmount()).add(amount));
		}
		q.sanitizeForUpdate();
		mapper.update(q);
	}
}
