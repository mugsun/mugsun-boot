package com.mugsun.boot.common.crypto;

import java.util.List;
import java.util.Map;

/**
 * SM4 加密字段自检清单扩展点：允许各微服务仅申报本服务所属表和加密列，
 * 避免每个微服务启动时跨服务全库扫描全部业务表。未注册任何实现时自动退回全量默认清单。
 */
@FunctionalInterface
public interface Sm4EncryptedFieldProvider {

	/** 返回本模块需要自检的表名到加密列名列表的映射 */
	Map<String, List<String>> encryptedFields();
}
