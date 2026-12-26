package com.mugsun.boot.security;

import com.mugsun.core.tool.exception.ServiceException;

/**
 * 密码 KDF 并发信号量饱和异常：Argon2id 内存硬哈希达到并发上限且等待超时时快速拒绝，
 * 由 {@link KdfBusyExceptionAdvice} 映射为 HTTP 503，防止并发登录洪峰耗尽堆外/原生内存。
 */
public class KdfBusyException extends ServiceException {

	public KdfBusyException(String message) {
		super(message);
	}
}
