package com.mugsun.boot.system.spi;

import java.util.Collection;

/**
 * 附件登记与头像校验扩展点：单体版直连本地附件表，微服务版委托文件和短信服务执行。
 */
public interface AttachPort {

	/** 按编号查询附件摘要；不存在返回 {@code null} */
	AttachSummary findSummaryById(Long id);

	/** 按编号批量删除附件登记 */
	void deleteBatchByIds(Collection<Long> ids);

	/**
	 * 校验该头像入参对应的附件属于本人、本租户且为公开访问，通过返回应写入用户表的规范地址；
	 * 校验不通过抛出业务异常。
	 */
	String resolveBindableAvatarUrl(String avatar, long userId, String tenantId);
}
