package com.mugsun.boot.system.spi;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 组织与用户目录只读端口。
 * <p>单体版由 {@code LocalOrgDirectoryPort} 查本库；微服务版由非 system 服务经内部接口远程调用 system。
 */
public interface OrgDirectoryPort {

	/** 按用户 ID 查基础资料（忽略租户过滤）；不存在返回 null */
	UserProfile findUserById(Long userId);

	/** 按用户 ID 集合批量查基础资料（按当前租户过滤） */
	Map<Long, UserProfile> findUsersByIds(Collection<Long> userIds);

	/** 按用户 ID 集合批量查展示名（昵称优先，否则用户名；按当前租户过滤） */
	Map<Long, String> findDisplayNamesByIds(Collection<Long> userIds);

	/** 按用户名或昵称关键字模糊查匹配的用户 ID 列表（按当前租户过滤） */
	List<Long> findUserIdsByKeyword(String keyword);

	/** 查用户下拉选项（给 ids 精确回显，否则取当前租户启用用户按关键字模糊筛选） */
	List<UserOption> searchUserOptions(String keyword, List<Long> ids);

	/** 按部门 ID 集合批量查部门名称（按当前租户过滤） */
	Map<Long, String> findDeptNamesByIds(Collection<Long> deptIds);

	/** 查指定租户下启用状态的管理员（role_code=admin）用户 ID 列表 */
	List<Long> findActiveAdminUserIds(String tenantId);
}
