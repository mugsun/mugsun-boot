package com.mugsun.boot.notify.controller;

import com.mugsun.boot.common.constant.NotifyConstants;
import com.mugsun.boot.common.mask.ContactMask;
import com.mugsun.boot.notify.entity.SysNotifyRecord;

import java.time.LocalDateTime;

/** 对外流水不包含租约标识，渠道回显的联系方式同样脱敏。 */
public record NotifyRecordVO(Long id, Long batchId, String tenantId, String templateCode, String channel,
							 Long receiverId, String receiverContact, String subject, String content,
							 String contentSummary, String status, String errorMsg, Long costMs,
							 Integer retryCount, LocalDateTime nextRetryTime, LocalDateTime createTime,
							 LocalDateTime updateTime) {
	public static NotifyRecordVO from(SysNotifyRecord row) {
		if (row == null) {
			return null;
		}
		String raw = row.getReceiverContact();
		String masked = raw == null ? null : switch (row.getChannel()) {
			case NotifyConstants.CHANNEL_SMS -> ContactMask.phone(raw);
			case NotifyConstants.CHANNEL_MAIL -> ContactMask.email(raw);
			case null, default -> "***";
		};
		return new NotifyRecordVO(row.getId(), row.getBatchId(), row.getTenantId(), row.getTemplateCode(),
			row.getChannel(), row.getReceiverId(), masked, redact(row.getSubject(), raw, masked),
			redact(row.getContent(), raw, masked), redact(row.getContentSummary(), raw, masked),
			row.getStatus(), redact(row.getErrorMsg(), raw, masked), row.getCostMs(), row.getRetryCount(),
			row.getNextRetryTime(), row.getCreateTime(), row.getUpdateTime());
	}

	private static String redact(String text, String raw, String masked) {
		return text == null || raw == null || raw.isBlank() ? text : text.replace(raw, masked == null ? "***" : masked);
	}
}
