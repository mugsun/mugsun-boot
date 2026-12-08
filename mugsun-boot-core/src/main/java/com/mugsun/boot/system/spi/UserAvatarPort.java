package com.mugsun.boot.system.spi;

/**
 * 用户头像写入扩展点：单体版直写本地 sys_user.avatar，微服务版由文件和短信服务或登录服务委托 system 服务写入。
 */
@FunctionalInterface
public interface UserAvatarPort {

	/** 更新指定用户的头像地址 */
	void write(long userId, String avatar);
}
