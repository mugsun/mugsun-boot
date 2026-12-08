package com.mugsun.boot.feedback.spi;

/**
 * 意见反馈与附件的关联摘要（纯数据对象，零实体依赖）。
 */
public record FeedbackAttachRef(
	Long feedbackId,
	Long attachId,
	Long userId
) {
}
