package com.mugsun.boot.ai.service;

import com.mugsun.boot.common.web.PageBounds;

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
		return mapper.paginate(PageBounds.num(pageNum), PageBounds.size(pageSize), QueryWrapper.create().orderBy("id", false));
	}

	public AiQuota submit(AiQuota body) {
		moduleService.requireEnabled();
		if (body == null) {
			throw new ServiceException("请填写配额配置后再保存");
		}
		String period = (body.getPeriod() == null || body.getPeriod().isBlank()) ? "month" : body.getPeriod().trim();
		if (!List.of("day", "week", "month", "year").contains(period)) {
			throw new ServiceException("配额周期请选择 day / week / month / year");
		}
		if (body.getTokenLimit() != null && body.getTokenLimit() < 0) {
			throw new ServiceException("Token 上限不能为负数");
		}
		if (body.getAmountLimit() != null && body.getAmountLimit().signum() < 0) {
			throw new ServiceException("金额上限不能为负数");
		}
		if (body.getWarnRatio() != null && (body.getWarnRatio() < 1 || body.getWarnRatio() > 100)) {
			throw new ServiceException("告警阈值请填 1 到 100");
		}
		String overAction = (body.getOverAction() == null || body.getOverAction().isBlank())
			? "reject" : body.getOverAction().trim().toLowerCase();
		if ("warn_only".equals(overAction)) {
			overAction = "warn";
		}
		if (!List.of("reject", "block", "warn").contains(overAction)) {
			throw new ServiceException("超限动作请选择 reject 或 warn");
		}
		Integer status = body.getStatus() == null ? AiConstants.STATUS_ENABLE : body.getStatus();
		if (status != 0 && status != 1) {
			throw new ServiceException("状态请选择启用或停用");
		}
		if (body.getId() == null) {
			AiQuota row = new AiQuota();
			row.sanitizeForInsert();
			row.setTenantId(TenantContext.current());
			row.setPeriod(period);
			row.setTokenLimit(body.getTokenLimit());
			row.setAmountLimit(body.getAmountLimit());
			row.setWarnRatio(body.getWarnRatio());
			row.setOverAction(overAction);
			row.setStatus(status);
			// 新建配额从 0 累计，不接受外部伪造已用量
			row.setUsedTokens(0L);
			row.setUsedAmount(java.math.BigDecimal.ZERO);
			mapper.insert(row);
			return row;
		}
		AiQuota db = mapper.selectOneById(body.getId());
		if (db == null) {
			throw new ServiceException("配额配置不存在或已被删除");
		}
		// 更新仅白名单拷贝配置字段，严禁外部篡改 tenantId / usedTokens / usedAmount
		db.setPeriod(period);
		db.setTokenLimit(body.getTokenLimit());
		db.setAmountLimit(body.getAmountLimit());
		db.setWarnRatio(body.getWarnRatio());
		db.setOverAction(overAction);
		db.setStatus(status);
		db.sanitizeForUpdate();
		mapper.update(db);
		return db;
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
		// 金额闸门：已用金额达到金额上限且策略为拒绝时同步拦截
		if (reject && q.getAmountLimit() != null && q.getAmountLimit().signum() > 0
			&& q.getUsedAmount() != null && q.getUsedAmount().compareTo(q.getAmountLimit()) >= 0) {
			throw new ServiceException(AiConstants.MSG_QUOTA_EXCEEDED);
		}
	}

	public void consume(String tenantId, long tokens) {
		consume(tenantId, tokens, null);
	}

	/** 调用成功后把实际消耗原子记进配额（单条 SQL 累加，防并发丢失更新与配额穿仓） */
	public void consume(String tenantId, long tokens, java.math.BigDecimal amount) {
		long deltaTokens = Math.max(0L, tokens);
		java.math.BigDecimal deltaAmount = (amount == null || amount.signum() <= 0)
			? java.math.BigDecimal.ZERO : amount;
		if (deltaTokens == 0 && deltaAmount.signum() == 0) {
			return;
		}
		String tid = tenantId == null || tenantId.isBlank() ? TenantContext.current() : tenantId;
		List<AiQuota> list = mapper.selectListByQuery(
			QueryWrapper.create().eq("tenant_id", tid).eq("status", AiConstants.STATUS_ENABLE).orderBy("id", false).limit(1));
		if (list.isEmpty()) {
			return;
		}
		mapper.addUsageAtomic(list.get(0).getId(), tid, deltaTokens, deltaAmount);
	}
}
