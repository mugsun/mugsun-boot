package com.mugsun.boot.ai.service;

import com.mugsun.boot.ai.entity.AiBill;
import com.mugsun.boot.ai.entity.AiMessage;
import com.mugsun.boot.ai.entity.AiQuotaReservation;
import com.mugsun.boot.ai.mapper.AiBillMapper;
import com.mugsun.boot.ai.mapper.AiMessageMapper;
import com.mugsun.boot.ai.mapper.AiSessionMapper;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.query.QueryWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.util.Objects;

/** 所有外部调用均在事务外完成。请求流水是账单和会话增量唯一的写入许可。 */
@Service
public class AiSettlementService {
	private static final Logger log = LoggerFactory.getLogger(AiSettlementService.class);
	// 内部持久化格式不经过 HTTP 字段掩码或长整型展示转换。
	private static final JsonMapper JSON = JsonMapper.builder().build();

	private record Payload(AiBill bill, AiMessage reply, int messageDelta) {}

	private final AiQuotaBizService quotas;
	private final AiBillMapper bills;
	private final AiMessageMapper messages;
	private final AiSessionMapper sessions;

	public AiSettlementService(AiQuotaBizService quotas, AiBillMapper bills, AiMessageMapper messages,
							   AiSessionMapper sessions) {
		this.quotas = quotas;
		this.bills = bills;
		this.messages = messages;
		this.sessions = sessions;
	}

	/** 事务代理返回后再补记，确保结算回滚已释放流水行锁，也能捕获提交阶段异常。 */
	public static void settleOrDefer(AiSettlementService settlement, AiQuotaBizService quotas,
									AiBill bill, AiMessage reply, int messageDelta) {
		try {
			if (!settlement.settle(bill, reply, messageDelta)) {
				throw new ServiceException("本次调用未能结算，请稍后重试");
			}
		} catch (RuntimeException failure) {
			try {
				String payload = JSON.writeValueAsString(new Payload(bill, reply, messageDelta));
				Runnable save = () -> quotas.markPendingSettlement(bill.getTenantId(), bill.getRequestId(),
					bill.getTotalTokens(), bill.getAmount(), payload);
				try {
					save.run();
				} catch (RuntimeException firstFailure) {
					// 连接中断或提交回执丢失时重试一次，状态条件防止覆盖已入账请求。
					save.run();
				}
			} catch (RuntimeException pendingFailure) {
				log.error("AI 待结算记录失败 requestId={} errorType={}", bill.getRequestId(),
					pendingFailure.getClass().getSimpleName());
				if (pendingFailure != failure) {
					failure.addSuppressed(pendingFailure);
				}
			}
			throw failure;
		}
	}

	@Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
	public boolean reconcilePending(AiQuotaReservation row) {
		if (!"PENDING_SETTLE".equals(row.getReservationStatus())) {
			return false;
		}
		String json = row.getSettlementPayload();
		if (json == null || json.isBlank()) {
			throw new IllegalStateException("Missing pending settlement");
		}
		Payload payload;
		try {
			payload = JSON.readValue(json, Payload.class);
		} catch (JacksonException invalid) {
			throw new IllegalStateException("Malformed pending settlement", invalid);
		}
		var bill = payload == null ? null : payload.bill();
		if (bill == null || bill.getTotalTokens() == null || bill.getAmount() == null
			|| !Objects.equals(row.getTenantId(), bill.getTenantId())
			|| !Objects.equals(row.getRequestId(), bill.getRequestId())
			|| row.getActualTokens() == null || row.getActualTokens() != bill.getTotalTokens().longValue()
			|| row.getActualAmount() == null || row.getActualAmount().compareTo(bill.getAmount()) != 0) {
			throw new IllegalStateException("Inconsistent pending settlement");
		}
		return settle(bill, payload.reply(), payload.messageDelta());
	}

	@Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
	public boolean settle(AiBill bill, AiMessage reply, int messageDelta) {
		String tid = bill.getTenantId();
		if (bill.getTotalTokens() == null || bill.getTotalTokens() < 0) {
			throw new IllegalArgumentException("Invalid usage");
		}
		if (reply != null && (!Objects.equals(tid, reply.getTenantId())
			|| !Objects.equals(bill.getRequestId(), reply.getOwnerRequestId())
			|| !Objects.equals(bill.getSessionId(), reply.getSessionId())
			|| !Objects.equals(bill.getMessageId(), reply.getId()))) {
			throw new IllegalArgumentException("Inconsistent generation identity");
		}
		bill.setAmount(AiQuotaBizService.money(bill.getAmount()));
		if (tid == null || tid.isBlank() || bill.getRequestId() == null || bill.getRequestId().isBlank()) {
			throw new IllegalArgumentException("Missing billing identity");
		}
		var existing = bills.selectOneByQuery(QueryWrapper.create().eq("tenant_id", tid)
			.eq("request_id", bill.getRequestId()));
		if (existing != null) {
			// 账单是已入账凭据。只收口残留预留，绝不重放会话增量。
			quotas.confirmExistingBill(tid, bill.getRequestId(), existing.getTotalTokens(), existing.getAmount());
			return false;
		}
		try {
			if (!quotas.confirm(tid, bill.getRequestId(), bill.getTotalTokens(), bill.getAmount())) {
				return false;
			}
		} catch (DuplicateKeyException concurrentReplay) {
			TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
			return false;
		}
		if (bills.insert(bill) != 1) {
			throw new IllegalStateException("Bill insert failed");
		}
		if (reply != null && messages.finishGeneration(reply) != 1) {
			// 新代次已接管，保留旧请求实际产生的费用，不增加已被替代的回复条数。
			messageDelta = 0;
		}
		if (bill.getSessionId() != null && sessions.addTotals(tid, bill.getSessionId(),
				bill.getTotalTokens(), messageDelta) != 1) {
			throw new IllegalStateException("Session update failed");
		}
		return true;
	}
}
