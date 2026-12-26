package com.mugsun.boot.feedback.spi;

/**
 * 意见反馈附件关联查询扩展点：解耦文件服务读取反馈附件时对 sys_feedback 表的直连。
 */
@FunctionalInterface
public interface FeedbackLookupPort {

	/** 按反馈编号查询其关联附件编号与提交人编号；不存在返回 {@code null} */
	FeedbackAttachRef findAttachRef(Long feedbackId);
}
