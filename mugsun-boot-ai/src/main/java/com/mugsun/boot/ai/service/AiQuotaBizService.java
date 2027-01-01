package com.mugsun.boot.ai.service;

import com.mugsun.boot.common.web.PageBounds;

import com.mugsun.boot.ai.AiConstants;
import com.mugsun.boot.ai.AiModuleService;
import com.mugsun.boot.ai.entity.AiQuota;
import com.mugsun.boot.ai.mapper.AiQuotaMapper;
import com.mugsun.boot.ai.mapper.AiQuotaReservationMapper;
import com.mugsun.boot.ai.entity.AiQuotaReservation;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.StringJoiner;
import java.util.TreeMap;
import java.util.Map;

@Service
public class AiQuotaBizService {

	private final AiModuleService moduleService;
	private final AiQuotaMapper mapper;

	private final AiQuotaReservationMapper reservations;

	public AiQuotaBizService(AiModuleService moduleService, AiQuotaMapper mapper,
							 AiQuotaReservationMapper reservations) {
		this.reservations = reservations;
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
			row.setAmountLimit(body.getAmountLimit() == null ? null : money(body.getAmountLimit()));
			row.setWarnRatio(body.getWarnRatio());
			row.setOverAction(overAction);
			row.setStatus(status);
			// 新建配额从 0 累计，不接受外部伪造已用量
			row.setUsedTokens(0L);
			row.setUsedAmount(money(null));
			row.setResetTime(nextReset(period, LocalDateTime.now()));
			mapper.insert(row);
			return row;
		}
		AiQuota existing = mapper.selectOneById(body.getId());
		if (existing == null) {
			throw new ServiceException("配额配置不存在或已被删除");
		}
		// 只更新配置字段。回写查询快照中的 usedTokens/usedAmount 会覆盖同时发生的扣减。
		AiQuota db = new AiQuota();
		db.setId(existing.getId());
		db.setPeriod(period);
		db.setTokenLimit(body.getTokenLimit());
		db.setAmountLimit(body.getAmountLimit() == null ? null : money(body.getAmountLimit()));
		db.setWarnRatio(body.getWarnRatio());
		db.setOverAction(overAction);
		db.setStatus(status);
		db.sanitizeForUpdate();
		mapper.update(db);
		return mapper.selectOneById(existing.getId());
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

	static BigDecimal money(BigDecimal value) {
		return (value == null ? BigDecimal.ZERO : value.max(BigDecimal.ZERO)).setScale(6, RoundingMode.HALF_UP);
	}

	static LocalDateTime nextReset(String period, LocalDateTime now) {
		LocalDate today = now.toLocalDate();
		return (switch (period) {
			case "day" -> today.plusDays(1);
			case "week" -> today.with(TemporalAdjusters.next(DayOfWeek.MONDAY));
			case "year" -> today.plusYears(1).withDayOfYear(1);
			default -> today.plusMonths(1).withDayOfMonth(1);
		}).atStartOfDay();
	}

	private List<AiQuota> active(String tid) {
		return mapper.selectListByQuery(QueryWrapper.create().eq("tenant_id", tid)
			.eq("status", AiConstants.STATUS_ENABLE).orderBy("id", true));
	}

	/** 尚未预留的调用方使用的只读预检，过期窗口由写入事务推进。 */
	public void assertWithinQuota(String tenantId, long estimateTokens) {
		moduleService.requireEnabled();
		String tid = tenantId == null || tenantId.isBlank() ? TenantContext.current() : tenantId;
		if (tid == null || tid.isBlank()) {
			return;
		}
		LocalDateTime now = LocalDateTime.now();
		for (AiQuota q : active(tid)) {
			if ("warn".equalsIgnoreCase(q.getOverAction()) || "warn_only".equalsIgnoreCase(q.getOverAction())) {
				continue;
			}
			boolean expired = q.getResetTime() != null && !q.getResetTime().isAfter(now);
			long used = expired || q.getUsedTokens() == null ? 0 : q.getUsedTokens();
			long limit = q.getTokenLimit() == null ? 0 : q.getTokenLimit();
			if (limit > 0 && used > limit - Math.max(0L, estimateTokens)
				|| !expired && money(q.getAmountLimit()).signum() > 0
				&& money(q.getUsedAmount()).compareTo(q.getAmountLimit()) >= 0) {
				throw new ServiceException(AiConstants.MSG_QUOTA_EXCEEDED);
			}
		}
	}

	@Transactional(rollbackFor = Exception.class)
	public void consume(String tenantId, long tokens) {
		consume(tenantId, tokens, null);
	}

	@Transactional(rollbackFor = Exception.class)
	public void consume(String tenantId, long tokens, BigDecimal amount) {
		String tid = tenantId == null || tenantId.isBlank() ? TenantContext.current() : tenantId;
		if (tid != null && !tid.isBlank()) {
			charge(active(tid), tid, Math.max(0, tokens), money(amount), LocalDateTime.now());
		}
	}

	private static LocalDateTime windowEnd(AiQuota quota, LocalDateTime now) {
		LocalDateTime end = quota.getResetTime();
		return end != null && end.isAfter(now) ? end : nextReset(quota.getPeriod(), now);
	}

	/** 使用同一份按 id 升序读取的快照。窗口已被推进时，条件更新会重新核对截止时间。 */
	private void charge(List<AiQuota> targets, String tid, long tokens, BigDecimal amount, LocalDateTime now) {
		for (AiQuota q : targets) {
			LocalDateTime until = windowEnd(q, now);
			if (!until.equals(q.getResetTime())) {
				mapper.advance(q.getId(), tid, q.getPeriod(), now, until);
			}
			if (mapper.addUsageAtomic(q.getId(), tid, tokens, amount, until) != 1) {
				throw new ServiceException(AiConstants.MSG_QUOTA_EXCEEDED);
			}
		}
	}

	@Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
	public void reserve(String tid, String rid, long tokens, BigDecimal amount) {
		moduleService.requireEnabled();
		LocalDateTime now = LocalDateTime.now();
		AiQuotaReservation row = ledger(tid, rid, now);
		row.setEstimatedTokens(Math.max(0, tokens));
		row.setEstimatedAmount(money(amount));
		row.setReservationStatus("RESERVED");
		// 与结算、释放、回收保持相同的加锁顺序：请求流水在前，配额行在后。
		List<AiQuota> targets = active(tid);
		row.setQuotaIds(encodeWindows(targets, now));
		try {
			insert(row);
		} catch (DuplicateKeyException duplicate) {
			throw new ServiceException("该请求正在生成回复，请勿重复发送");
		}
		charge(targets, tid, row.getEstimatedTokens(), row.getEstimatedAmount(), now);
	}

	private static String encodeWindows(List<AiQuota> targets, LocalDateTime now) {
		StringJoiner ids = new StringJoiner(",");
		long previous = 0;
		for (AiQuota quota : targets) {
			// active() 按正数主键升序读取，同一配额不能预扣两次。
			if (quota.getId() == null || quota.getId() <= previous) {
				throw new IllegalStateException("Invalid quota order or ID");
			}
			previous = quota.getId();
			ids.add(previous + "@" + windowEnd(quota, now));
		}
		return ids.toString();
	}

	private static Map<Long, LocalDateTime> decodeWindows(String ids) {
		var windows = new TreeMap<Long, LocalDateTime>();
		if (ids == null || ids.isEmpty()) {
			return windows;
		}
		for (String target : ids.split(",", -1)) {
			int at = target.indexOf('@');
			if (at <= 0 || at > 19 || at != target.lastIndexOf('@')) {
				throw new IllegalStateException("Invalid quota window");
			}
			try {
				long id = Long.parseLong(target, 0, at, 10);
				LocalDateTime until = LocalDateTime.parse(target.substring(at + 1));
				if (id <= 0 || !Long.toString(id).equals(target.substring(0, at)) || windows.put(id, until) != null) {
					throw new IllegalStateException("Invalid or duplicate quota ID");
				}
			} catch (NumberFormatException | DateTimeParseException ex) {
				throw new IllegalStateException("Invalid quota window", ex);
			}
		}
		return windows;
	}

	private AiQuotaReservation ledger(String tid, String rid, LocalDateTime now) {
		if (tid == null || tid.isBlank() || rid == null || rid.isBlank()) {
			throw new IllegalArgumentException("Missing billing identity");
		}
		AiQuotaReservation row = new AiQuotaReservation();
		row.sanitizeForInsert();
		row.setTenantId(tid);
		row.setRequestId(rid);
		row.setExpireAt(now.plusMinutes(15));
		row.setCreateTime(now);
		row.setUpdateTime(now);
		return row;
	}

	private void insert(AiQuotaReservation row) {
		if (reservations.insert(row) != 1) {
			throw new IllegalStateException("Reservation insert failed");
		}
	}

	private AiQuotaReservation find(String tid, String rid) {
		return reservations.selectOneByQuery(QueryWrapper.create().eq("tenant_id", tid).eq("request_id", rid));
	}

	/** 只保存待对账的实际用量，不在此处冲抵预扣。 */
	@Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
	public void markPendingSettlement(String tid, String rid, long tokens, BigDecimal amount, String payload) {
		if (tokens < 0 || payload == null || payload.isBlank()) {
			throw new IllegalArgumentException("Invalid pending settlement");
		}
		if (reservations.transition(tid, rid, "PENDING_SETTLE", tokens, money(amount), LocalDateTime.now(), payload) == 1) {
			return;
		}
		var row = find(tid, rid);
		if (row == null || !("PENDING_SETTLE".equals(row.getReservationStatus()) || "SETTLED".equals(row.getReservationStatus()))) {
			throw new IllegalStateException("Reservation unavailable for settlement");
		}
	}

	void confirmExistingBill(String tid, String rid, long tokens, BigDecimal amount) {
		transition(find(tid, rid), "SETTLED", tokens, money(amount));
	}

	/** 与账单、回复及会话增量共用调用方的结算事务。 */
	boolean confirm(String tid, String rid, long tokens, BigDecimal amount) {
		var row = find(tid, rid);
		if (row != null) {
			return transition(row, "SETTLED", tokens, amount);
		}
		// 未预留的调用先以唯一键抢占。并发插入冲突必须回滚，不能在 PG 已失败的事务里继续写。
		row = ledger(tid, rid, LocalDateTime.now());
		row.setEstimatedTokens(0L);
		row.setEstimatedAmount(money(null));
		row.setActualTokens(tokens);
		row.setActualAmount(amount);
		row.setReservationStatus("SETTLED");
		insert(row);
		consume(tid, tokens, amount);
		return true;
	}

	@Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
	public void release(String tid, String rid) {
		transition(find(tid, rid), "RELEASED", 0, money(null));
	}

	@Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
	public void expire(AiQuotaReservation row) {
		transition(row, "EXPIRED", 0, money(null));
	}

	private boolean transition(AiQuotaReservation row, String state, long tokens, BigDecimal amount) {
		if (row == null || reservations.transition(row.getTenantId(), row.getRequestId(), state,
				tokens, amount, LocalDateTime.now(), null) != 1) {
			return false;
		}
		// 按数值主键排序，跨期后只调整未重置的窗口。
		decodeWindows(row.getQuotaIds()).forEach((id, until) -> mapper.adjust(id, row.getTenantId(),
			tokens - row.getEstimatedTokens(), amount.subtract(row.getEstimatedAmount()), until));
		return true;
	}
}
