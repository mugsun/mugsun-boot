package com.mugsun.boot.system.spi;

import com.mugsun.boot.common.constant.OssConstants;

import java.util.Collection;

/**
 * 附件登记与头像校验扩展点：单体版直连本地附件表，微服务版委托文件和短信服务执行。
 */
public interface AttachPort {

	/** 头像公开存放目录前缀 */
	String PATH_AVATAR = OssConstants.PATH_PUBLIC + "avatar/";

	/** 头像对外 URL 前缀（相对后端根，前端按其它接口同样的 baseURL 拼接） */
	String RAW_PREFIX = "/auth/avatar/raw/";

	/** 按编号查询附件摘要；不存在返回 {@code null} */
	AttachSummary findSummaryById(Long id);

	/** 按编号批量删除附件登记 */
	void deleteBatchByIds(Collection<Long> ids);

	/**
	 * 校验该头像入参对应的附件属于本人、本租户且为公开访问，通过返回应写入用户表的规范地址；
	 * 校验不通过抛出业务异常。
	 */
	String resolveBindableAvatarUrl(String avatar, long userId, String tenantId);

	/** 是不是头像区的附件：public 且位于 public/avatar/。匿名输出头像、绑定头像都按这个裁决 */
	static boolean isAvatarArea(String accessLevel, String path) {
		return OssConstants.ACCESS_PUBLIC.equals(accessLevel) && path != null
			&& path.startsWith(PATH_AVATAR) && !path.contains("..");
	}

	/** 从头像地址中提取附件编号；非规范前缀或非法数字返回 {@code null} */
	static Long rawIdOf(String value) {
		int idx = value.indexOf(RAW_PREFIX);
		if (idx < 0) {
			return null;
		}
		String tail = value.substring(idx + RAW_PREFIX.length());
		if (tail.isEmpty() || tail.length() > 19 || !tail.chars().allMatch(Character::isDigit)) {
			return null;
		}
		return Long.valueOf(tail);
	}
}
