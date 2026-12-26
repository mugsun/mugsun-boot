package com.mugsun.boot.system.service;

import com.mugsun.boot.common.constant.FlowConstants;
import com.mugsun.boot.common.constant.RoleConstants;
import com.mugsun.boot.system.spi.OrgDirectoryPort;
import com.mugsun.boot.system.spi.UserProfile;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 审批候选人解析引擎：把节点 permissionFlag 里的 storageId（role:/dept:/post:/user: 前缀或裸值）
 * 解析、合并成实际用户 id 集；并提供发起人部门负责人、兜底超管等派生查询。
 * <p>上下文无关的前缀在 PermissionHandler.convertPermissions 落库前解析；需实例上下文的占位
 * （发起人/部门负责人）在 assignment 监听器解析。
 * <p>全量组织查询经 {@link OrgDirectoryPort} 完成，流程服务不直连系统用户/角色/部门表，支持物理分库。
 */
@Service
public class HandlerSelectService {

	private final OrgDirectoryPort orgDirectory;

	public HandlerSelectService(OrgDirectoryPort orgDirectory) {
		this.orgDirectory = orgDirectory;
	}

	/** 当前操作应收口的租户：具体会话租户优先；平台超管「查看全部」时（current 为空）退回会话里自己的租户，
	 *  不再把租户条件整个去掉——去掉条件等于按角色码把所有租户的人都派进来。 */
	private String scopedTenant() {
		String tenant = com.mugsun.boot.tenant.TenantContext.current();
		if (tenant != null && !tenant.isBlank()) {
			return tenant;
		}
		try {
			Object own = cn.dev33.satoken.stp.StpUtil.getSession()
				.get(com.mugsun.boot.tenant.TenantContext.TENANT_SESSION_KEY);
			return own == null || own.toString().isBlank() ? null : own.toString();
		} catch (RuntimeException e) {
			return null;
		}
	}

	/** 静态前缀解析：role:/dept:/post:/user: → 用户 id；占位符与裸值原样透传（交监听器/引擎）。
	 *  按当前操作应收口的租户（{@link #scopedTenant()}）解析，不跨租户。 */
	public List<String> resolveStatic(List<String> flags) {
		return resolveStatic(flags, scopedTenant());
	}

	/** 在指定租户内做静态前缀解析。实例办理路径必须用发起人所属租户（见 {@link #resolveHandlers}）：
	 *  平台管理员在「查看全部」下办理别人的单子时，会话租户是平台租户，拿它收口会漏人；
	 *  不传（null）则像以前一样不限租户，只应在确无实例上下文的定义保存路径用。 */
	public List<String> resolveStatic(List<String> flags, String tenant) {
		Set<String> ids = new LinkedHashSet<>();
		if (flags == null) {
			return new ArrayList<>();
		}
		for (String f : flags) {
			if (f == null || f.isBlank()) {
				continue;
			}
			if (f.startsWith(FlowConstants.CANDIDATE_ROLE)) {
				ids.addAll(byRole(f.substring(FlowConstants.CANDIDATE_ROLE.length()), tenant));
			} else if (f.startsWith(FlowConstants.CANDIDATE_DEPT)) {
				ids.addAll(byDept(f.substring(FlowConstants.CANDIDATE_DEPT.length()), tenant));
			} else if (f.startsWith(FlowConstants.CANDIDATE_POST)) {
				ids.addAll(byPost(f.substring(FlowConstants.CANDIDATE_POST.length()), tenant));
			} else if (f.startsWith(FlowConstants.CANDIDATE_USER)) {
				ids.add(f.substring(FlowConstants.CANDIDATE_USER.length()));
			} else {
				// 裸值（userId / 旧流程角色码 / 占位符）透传
				ids.add(f);
			}
		}
		return new ArrayList<>(ids);
	}

	/** 某角色码下全部启用用户 id（按当前会话应收口租户，角色码跨租户同名，候选人解析不得跨租户派单） */
	public List<String> byRole(String roleCode) {
		return byRole(roleCode, scopedTenant());
	}

	/** 在指定租户内按角色选人；tenant 为空时不限租户（仅供确无租户上下文的场合，实例路径不要用） */
	public List<String> byRole(String roleCode, String tenant) {
		return orgDirectory.findUserIdsByRole(roleCode, tenant).stream().map(String::valueOf).toList();
	}

	/** 在指定租户内按角色选人（实例归属租户版，供 AI 转办等已有实例的路径用） */
	public List<String> byRoleInTenant(String roleCode, String tenant) {
		return byRole(roleCode, tenant);
	}

	/** 某部门下全部启用用户 id（按当前会话应收口租户） */
	public List<String> byDept(String deptId) {
		return byDept(deptId, scopedTenant());
	}

	private List<String> byDept(String deptId, String tenant) {
		Long id = asLong(deptId);
		if (id < 0) {
			return List.of();
		}
		return orgDirectory.findUserIdsByDept(id, tenant).stream().map(String::valueOf).toList();
	}

	/** 某岗位下全部启用用户 id（按当前会话应收口租户） */
	public List<String> byPost(String postId) {
		return byPost(postId, scopedTenant());
	}

	private List<String> byPost(String postId, String tenant) {
		Long id = asLong(postId);
		if (id < 0) {
			return List.of();
		}
		return orgDirectory.findUserIdsByPost(id, tenant).stream().map(String::valueOf).toList();
	}

	/** 某用户所在部门的负责人 id（sys_dept.leader_id） */
	public List<String> deptLeaderByUser(String userId) {
		Long id = asLong(userId);
		if (id < 0) {
			return List.of();
		}
		return orgDirectory.findDeptLeaderIdsByUser(id).stream().map(String::valueOf).toList();
	}

	/**
	 * 某用户所属的租户号，查不到返回 null。流程引擎的表不写租户，流程实例属于哪个租户一律按发起人算
	 * （FlowService.assertInstanceTenant 也是这个口径）。
	 */
	public String tenantOfUser(String userId) {
		if (userId == null || userId.isBlank()) {
			return null;
		}
		Long id = asLong(userId);
		if (id < 0) {
			return null;
		}
		UserProfile profile = orgDirectory.findUserById(id);
		return profile == null || profile.tenantId() == null ? null : profile.tenantId().trim();
	}

	/** 兜底办理人：超管用户 id 集（空候选/审批人==发起人时用，fail-closed） */
	public List<String> fallbackHandlers() {
		return byRole(RoleConstants.ADMIN);
	}

	/**
	 * 完整解析办理人（静态前缀 + 发起人/部门负责人占位 + 兜底），供 assignment 监听器与下一审批人预测复用。
	 * 输入可为原始 permissionFlag 拆分串（role:/dept:/...）或已过 convertPermissions 的列表（userId+占位）。
	 */
	public List<String> resolveHandlers(List<String> flags, String initiator) {
		// 按角色/部门/岗位选人必须收口到发起人所属租户：平台管理员在「查看全部」下办理时
		// 会话租户是平台租户、当前租户为空，两个口径都不对；用发起人租户才是这张单子自己的租户。
		String tenant = tenantOfUser(initiator);
		if (tenant == null || tenant.isBlank()) {
			tenant = scopedTenant();
		}
		Set<String> resolved = new LinkedHashSet<>();
		for (String p : resolveStatic(flags, tenant)) {
			if (FlowConstants.PLACEHOLDER_INITIATOR.equals(p)) {
				if (initiator != null) {
					resolved.add(initiator);
				}
			} else if (FlowConstants.PLACEHOLDER_DEPT_LEADER.equals(p)) {
				if (initiator != null) {
					resolved.addAll(deptLeaderByUser(initiator));
				}
			} else {
				resolved.add(p);
			}
		}
		// 兜底①：空候选 → 本租户超管；连超管都无 → 门控哨兵（fail-closed）
		if (resolved.isEmpty()) {
			resolved.addAll(byRole(RoleConstants.ADMIN, tenant));
			if (resolved.isEmpty()) {
				resolved.add(FlowConstants.GATE_SENTINEL);
			}
		}
		// 兜底②：办理人仅发起人本人 → 追加其他超管，防自审自批卡死
		if (initiator != null && resolved.size() == 1 && resolved.contains(initiator)) {
			byRole(RoleConstants.ADMIN, tenant).stream().filter(id -> !id.equals(initiator)).forEach(resolved::add);
		}
		return new ArrayList<>(resolved);
	}

	/** 用户 id 集 → 显示用 [{id, name}]；一次批量查端口避免 N+1；非用户标识回退为标识本身 */
	public List<Map<String, Object>> usernames(List<String> userIds) {
		if (userIds == null || userIds.isEmpty()) {
			return List.of();
		}
		Set<Long> numericIds = new LinkedHashSet<>();
		for (String id : userIds) {
			if (id != null && !id.isEmpty() && id.chars().allMatch(Character::isDigit)) {
				numericIds.add(Long.valueOf(id));
			}
		}
		Map<Long, String> names = numericIds.isEmpty() ? Map.of() : orgDirectory.findUsernamesByIds(numericIds);
		List<Map<String, Object>> result = new ArrayList<>(userIds.size());
		for (String id : userIds) {
			String name = id;
			if (id != null && !id.isEmpty() && id.chars().allMatch(Character::isDigit)) {
				String found = names.get(Long.valueOf(id));
				if (found != null && !found.isBlank()) {
					name = found;
				}
			}
			result.add(Map.of("id", id, "name", name));
		}
		return result;
	}

	private Long asLong(String s) {
		if (s == null || s.isBlank()) {
			return -1L;
		}
		try {
			return Long.valueOf(s.trim());
		} catch (NumberFormatException e) {
			return -1L;
		}
	}
}
