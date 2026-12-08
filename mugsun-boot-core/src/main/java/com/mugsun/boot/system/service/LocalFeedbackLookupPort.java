package com.mugsun.boot.system.service;

import com.mugsun.boot.feedback.entity.SysFeedback;
import com.mugsun.boot.feedback.mapper.SysFeedbackMapper;
import com.mugsun.boot.feedback.spi.FeedbackAttachRef;
import com.mugsun.boot.feedback.spi.FeedbackLookupPort;
import org.springframework.stereotype.Service;

/**
 * 意见反馈附件关联本地查库实现：单体版与微服务 system 服务内生效。
 */
@Service
public class LocalFeedbackLookupPort implements FeedbackLookupPort {

	private final SysFeedbackMapper feedbackMapper;

	public LocalFeedbackLookupPort(SysFeedbackMapper feedbackMapper) {
		this.feedbackMapper = feedbackMapper;
	}

	@Override
	public FeedbackAttachRef findAttachRef(Long feedbackId) {
		if (feedbackId == null) {
			return null;
		}
		SysFeedback feedback = feedbackMapper.selectOneById(feedbackId);
		if (feedback == null) {
			return null;
		}
		return new FeedbackAttachRef(feedback.getId(), feedback.getAttachId(), feedback.getUserId());
	}
}
