package com.mugsun.boot.system.service;

import com.mugsun.boot.common.constant.OssConstants;
import com.mugsun.boot.system.spi.AttachPort;
import com.mugsun.boot.system.spi.UserAvatarPort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 头像绑定：把本人上传的公开图片设成头像。零数据库直连，经 {@link AttachPort} 校验归属并经 {@link UserAvatarPort} 落库。
 */
@Service
public class AvatarBinder {

	public static final String PATH_AVATAR = OssConstants.PATH_PUBLIC + "avatar/";
	/** 头像对外 URL 前缀（相对后端根，前端按其它接口同样的 baseURL 拼接） */
	public static final String RAW_PREFIX = "/auth/avatar/raw/";

	private final AttachPort attachPort;
	private final UserAvatarPort avatarPort;

	public AvatarBinder(AttachPort attachPort, UserAvatarPort avatarPort) {
		this.attachPort = attachPort;
		this.avatarPort = avatarPort;
	}

	/**
	 * update-avatar 绑定：只允许本人上传、本租户、public 的附件；外链/他人/私有/不存在一律拒绝。
	 * 兼容两种入参：头像上传返回的 {@code /auth/avatar/raw/{id}}（可带 /api 或域名前缀），或附件登记 url。
	 * 头像区附件落库为规范 raw 地址，其余本人公开附件落库为其登记 url。
	 */
	@Transactional(rollbackFor = Exception.class)
	public String bind(String avatar, long userId, String tenantId) {
		String url = attachPort.resolveBindableAvatarUrl(avatar, userId, tenantId);
		avatarPort.write(userId, url);
		return url;
	}

	/** 是不是头像区的附件：public 且位于 public/avatar/。匿名输出头像、绑定头像都按这个裁决 */
	public static boolean isAvatarArea(String access, String path) {
		return OssConstants.ACCESS_PUBLIC.equals(access) && path != null
			&& path.startsWith(PATH_AVATAR) && !path.contains("..");
	}

	public static Long rawIdOf(String value) {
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
