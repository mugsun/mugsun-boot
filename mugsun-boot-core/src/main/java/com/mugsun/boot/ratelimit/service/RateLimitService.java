package com.mugsun.boot.ratelimit.service;

import com.mugsun.boot.common.web.PageBounds;

import com.mugsun.boot.ratelimit.RateLimitConstants;
import com.mugsun.boot.ratelimit.entity.SysRateLimit;
import com.mugsun.boot.ratelimit.mapper.SysRateLimitMapper;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;

/**
 * 动态限流规则管理服务：校验、增删改查、启停与多实例重载广播。
 */
@Service
public class RateLimitService {

	private static final int MAX_LIMIT_COUNT = 1_000_000;
	private static final int MAX_WINDOW_SECONDS = 86_400;

	private final SysRateLimitMapper rateLimitMapper;
	private final RateLimitRuleRegistry registry;

	public RateLimitService(SysRateLimitMapper rateLimitMapper, RateLimitRuleRegistry registry) {
		this.rateLimitMapper = rateLimitMapper;
		this.registry = registry;
	}

	public Page<SysRateLimit> page(long pageNum, long pageSize, String name, String pathPattern, Integer status) {
		QueryWrapper q = QueryWrapper.create().orderBy("id", false);
		if (name != null && !name.isBlank()) {
			q.like("rule_name", PageBounds.escapeLike(name.trim()));
		}
		if (pathPattern != null && !pathPattern.isBlank()) {
			q.like("path_pattern", PageBounds.escapeLike(pathPattern.trim()));
		}
		if (status != null) {
			q.eq("status", status);
		}
		return TenantContext.ignore(() -> rateLimitMapper.paginate(PageBounds.num(pageNum), PageBounds.size(pageSize), q));
	}

	public SysRateLimit detail(Long id) {
		if (id == null) {
			throw new ServiceException("请从列表里选择一条限流规则后再查看");
		}
		SysRateLimit rule = TenantContext.ignore(() -> rateLimitMapper.selectOneById(id));
		if (rule == null) {
			throw new ServiceException("限流规则不存在，或已被删除，请刷新列表后重试");
		}
		return rule;
	}

	public void submit(SysRateLimit input) {
		if (input == null) {
			throw new ServiceException("请填写限流规则后再保存");
		}
		String name = requireText(input.getRuleName(), "请填写规则名称", "规则名称请控制在 64 字以内", 64);
		String code = requireCode(input.getRuleCode());
		String path = requirePath(input.getPathPattern());
		String method = normalizeMethod(input.getHttpMethod());
		String type = normalizeType(input.getLimitType());
		int limitCount = requireRange(input.getLimitCount(), 1, MAX_LIMIT_COUNT,
			"窗口内允许次数请填写 1 到 1000000 之间的整数");
		int windowSeconds = requireRange(input.getWindowSeconds(), 1, MAX_WINDOW_SECONDS,
			"时间窗口秒数请填写 1 到 86400 之间的整数");
		int status = input.getStatus() == null ? RateLimitConstants.STATUS_ENABLE
			: (input.getStatus() == RateLimitConstants.STATUS_ENABLE ? RateLimitConstants.STATUS_ENABLE : RateLimitConstants.STATUS_DISABLE);
		String remark = input.getRemark() == null ? null : input.getRemark().trim();
		if (remark != null && remark.length() > 255) {
			throw new ServiceException("备注请控制在 255 字以内");
		}

		SysRateLimit sameCode = TenantContext.ignore(() ->
			rateLimitMapper.selectOneByQuery(QueryWrapper.create().eq("rule_code", code)));
		if (input.getId() == null) {
			if (sameCode != null) {
				throw new ServiceException("规则编码已存在。请换一个编码，或编辑原来那一条");
			}
			SysRateLimit row = new SysRateLimit();
			row.setRuleName(name);
			row.setRuleCode(code);
			row.setPathPattern(path);
			row.setHttpMethod(method);
			row.setLimitType(type);
			row.setLimitCount(limitCount);
			row.setWindowSeconds(windowSeconds);
			row.setStatus(status);
			row.setRemark(remark);
			row.sanitizeForInsert();
			TenantContext.ignore(() -> rateLimitMapper.insertSelective(row));
		} else {
			if (sameCode != null && !input.getId().equals(sameCode.getId())) {
				throw new ServiceException("规则编码已存在。请换一个编码，或编辑原来那一条");
			}
			SysRateLimit exist = TenantContext.ignore(() -> rateLimitMapper.selectOneById(input.getId()));
			if (exist == null) {
				throw new ServiceException("限流规则不存在，或已被删除，请刷新列表后重试");
			}
			exist.setRuleName(name);
			exist.setRuleCode(code);
			exist.setPathPattern(path);
			exist.setHttpMethod(method);
			exist.setLimitType(type);
			exist.setLimitCount(limitCount);
			exist.setWindowSeconds(windowSeconds);
			exist.setStatus(status);
			exist.setRemark(remark);
			exist.sanitizeForUpdate();
			TenantContext.ignore(() -> rateLimitMapper.update(exist));
		}
		registry.publishReload();
	}

	public void setStatus(Long id, int status) {
		SysRateLimit target = detail(id);
		if (Integer.valueOf(status).equals(target.getStatus())) {
			return;
		}
		target.setStatus(status);
		target.sanitizeForUpdate();
		TenantContext.ignore(() -> rateLimitMapper.update(target));
		registry.publishReload();
	}

	@Transactional(rollbackFor = Exception.class)
	public void remove(List<Long> ids) {
		if (ids == null || ids.isEmpty()) {
			throw new ServiceException("请从列表里选择要删除的限流规则");
		}
		PageBounds.requireBatchLimit(ids);
		int removed = 0;
		for (Long id : ids) {
			if (id != null && TenantContext.ignore(() -> rateLimitMapper.selectOneById(id)) != null) {
				TenantContext.ignore(() -> rateLimitMapper.deleteById(id));
				removed++;
			}
		}
		if (removed == 0) {
			throw new ServiceException("所选限流规则不存在或已被删除，请刷新列表后重试");
		}
		registry.publishReload();
	}

	private static String requireText(String raw, String empty, String tooLong, int max) {
		if (raw == null || raw.isBlank()) {
			throw new ServiceException(empty);
		}
		String text = raw.trim();
		if (text.length() > max) {
			throw new ServiceException(tooLong);
		}
		return text;
	}

	private static String requireCode(String raw) {
		if (raw == null || raw.isBlank() || !raw.trim().matches("^[A-Za-z][A-Za-z0-9_:-]{0,63}$")) {
			throw new ServiceException("规则编码请以字母开头，只能包含字母、数字、下划线、冒号或连字符");
		}
		return raw.trim();
	}

	private static String requirePath(String raw) {
		if (raw == null || raw.isBlank()) {
			throw new ServiceException("请填写接口路径模式");
		}
		String path = raw.trim();
		if (!path.startsWith("/") || path.length() > 128) {
			throw new ServiceException("接口路径模式须以 / 开头，且不超过 128 字符");
		}
		if (path.equals("/system/rate-limit") || path.startsWith("/system/rate-limit/")) {
			throw new ServiceException("限流规则管理自身路径不允许配置限流，避免误操作锁死管理入口");
		}
		return path;
	}

	private static String normalizeMethod(String raw) {
		String method = raw == null || raw.isBlank() ? RateLimitConstants.METHOD_ALL : raw.trim().toUpperCase(Locale.ROOT);
		if (!RateLimitConstants.VALID_METHODS.contains(method)) {
			throw new ServiceException("请求方法只支持 ALL、GET、POST、PUT、DELETE 或 PATCH");
		}
		return method;
	}

	private static String normalizeType(String raw) {
		String type = raw == null || raw.isBlank() ? RateLimitConstants.TYPE_IP : raw.trim().toUpperCase(Locale.ROOT);
		if (!RateLimitConstants.VALID_TYPES.contains(type)) {
			throw new ServiceException("限流维度只支持 GLOBAL、IP、USER 或 TENANT");
		}
		return type;
	}

	private static int requireRange(Integer value, int min, int max, String msg) {
		if (value == null || value < min || value > max) {
			throw new ServiceException(msg);
		}
		return value;
	}
}
