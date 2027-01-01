package com.mugsun.boot.ai.entity;

import com.mugsun.core.mybatis.base.BaseEntity;
import com.mybatisflex.annotation.Table;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Table("ai_quota_reservation")
public class AiQuotaReservation extends BaseEntity {
	private String tenantId;
	private String requestId;
	private String reservationStatus;
	private Long estimatedTokens;
	private Long actualTokens;
	private BigDecimal estimatedAmount;
	private BigDecimal actualAmount;
	private String quotaIds;
	private String settlementPayload;
	private LocalDateTime expireAt;

	public String getTenantId() {
		return tenantId;
	}

	public void setTenantId(String tenantId) {
		this.tenantId = tenantId;
	}

	public String getRequestId() {
		return requestId;
	}

	public void setRequestId(String requestId) {
		this.requestId = requestId;
	}

	public String getReservationStatus() {
		return reservationStatus;
	}

	public void setReservationStatus(String reservationStatus) {
		this.reservationStatus = reservationStatus;
	}

	public Long getEstimatedTokens() {
		return estimatedTokens;
	}

	public void setEstimatedTokens(Long estimatedTokens) {
		this.estimatedTokens = estimatedTokens;
	}

	public Long getActualTokens() {
		return actualTokens;
	}

	public void setActualTokens(Long actualTokens) {
		this.actualTokens = actualTokens;
	}

	public BigDecimal getEstimatedAmount() {
		return estimatedAmount;
	}

	public void setEstimatedAmount(BigDecimal estimatedAmount) {
		this.estimatedAmount = estimatedAmount;
	}

	public BigDecimal getActualAmount() {
		return actualAmount;
	}

	public void setActualAmount(BigDecimal actualAmount) {
		this.actualAmount = actualAmount;
	}

	public String getSettlementPayload() {
		return settlementPayload;
	}

	public void setSettlementPayload(String settlementPayload) {
		this.settlementPayload = settlementPayload;
	}

	public String getQuotaIds() {
		return quotaIds;
	}

	public void setQuotaIds(String quotaIds) {
		this.quotaIds = quotaIds;
	}

	public LocalDateTime getExpireAt() {
		return expireAt;
	}

	public void setExpireAt(LocalDateTime expireAt) {
		this.expireAt = expireAt;
	}
}
