package com.mugsun.boot.ratelimit.service;

import com.mugsun.boot.common.web.HighVolumePageHelper;
import com.mugsun.boot.common.web.PageBounds;

import com.mugsun.boot.ratelimit.entity.SysRateLimit;
import com.mugsun.boot.ratelimit.entity.SysRateLimitLog;
import com.mugsun.boot.ratelimit.mapper.SysRateLimitLogMapper;
import com.mugsun.boot.tenant.TenantContext;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

/**
 * 动态限流触发日志服务：异步记录被限流拦截的请求，支持分页查询与清空。
 */
@Service
public class RateLimitLogService {

	private static final Logger log = LoggerFactory.getLogger(RateLimitLogService.class);

	private final SysRateLimitLogMapper logMapper;
	private final boolean demoMode;

	public RateLimitLogService(SysRateLimitLogMapper logMapper,
							   @Value("${mugsun.demo.enabled:false}") boolean demoMode) {
		this.logMapper = logMapper;
		this.demoMode = demoMode;
	}

	/** 异步落库一条限流触发记录（演示模式下跳过写入） */
	@Async
	public void recordHit(SysRateLimit rule, String requestPath, String httpMethod,
						  String limitKey, String clientIp, Long userId, String tenantId, String userAgent) {
		if (demoMode || rule == null) {
			return;
		}
		try {
			SysRateLimitLog entry = new SysRateLimitLog();
			entry.setRuleId(rule.getId());
			entry.setRuleCode(truncate(rule.getRuleCode(), 64));
			entry.setRuleName(truncate(rule.getRuleName(), 64));
			entry.setRequestPath(truncate(requestPath, 255));
			entry.setHttpMethod(truncate(httpMethod, 16));
			entry.setLimitType(truncate(rule.getLimitType(), 16));
			entry.setLimitKey(truncate(limitKey, 128));
			entry.setClientIp(truncate(clientIp, 64));
			entry.setUserId(userId);
			entry.setTenantId(truncate(tenantId, 32));
			entry.setLimitCount(rule.getLimitCount());
			entry.setWindowSeconds(rule.getWindowSeconds());
			entry.setUserAgent(truncate(userAgent, 255));
			TenantContext.ignore(() -> logMapper.insertSelective(entry));
		} catch (RuntimeException e) {
			log.warn("写入限流触发日志失败 ruleCode={}: {}", rule.getRuleCode(), e.getMessage());
		}
	}

	/** 分页查询限流触发日志 */
	public Page<SysRateLimitLog> page(long pageNum, long pageSize, String ruleCode, String requestPath, String clientIp) {
		String filterKey = String.join("|",
			ruleCode == null ? "" : ruleCode.trim(),
			requestPath == null ? "" : requestPath.trim(),
			clientIp == null ? "" : clientIp.trim());
		return TenantContext.ignore(() -> HighVolumePageHelper.paginateByIdDesc(
			logMapper, "sys_rate_limit_log", "ALL_PLATFORM", filterKey,
			PageBounds.num(pageNum), PageBounds.size(pageSize), () -> {
				QueryWrapper q = QueryWrapper.create();
				if (ruleCode != null && !ruleCode.isBlank()) {
					q.like("rule_code", PageBounds.escapeLike(ruleCode.trim()));
				}
				if (requestPath != null && !requestPath.isBlank()) {
					q.like("request_path", PageBounds.escapeLike(requestPath.trim()));
				}
				if (clientIp != null && !clientIp.isBlank()) {
					q.like("client_ip", PageBounds.escapeLike(clientIp.trim()));
				}
				return q;
			}, SysRateLimitLog::getId));
	}

	/** 清空全部限流触发日志 */
	public void clear() {
		TenantContext.ignore(() -> logMapper.deleteByQuery(QueryWrapper.create().ge("id", 0)));
	}

	private static String truncate(String s, int max) {
		if (s == null || s.length() <= max) {
			return s;
		}
		return s.substring(0, max);
	}
}
