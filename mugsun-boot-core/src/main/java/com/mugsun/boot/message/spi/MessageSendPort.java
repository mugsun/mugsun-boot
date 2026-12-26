package com.mugsun.boot.message.spi;

import java.util.List;

/**
 * 站内信系统消息发送扩展点：单体版直连本地消息服务，微服务版委托 system 服务发送。
 */
@FunctionalInterface
public interface MessageSendPort {

	/** 发送一条系统站内信给指定接收人列表 */
	void sendSystem(String title, String content, String msgType, List<Long> recipientIds);
}
