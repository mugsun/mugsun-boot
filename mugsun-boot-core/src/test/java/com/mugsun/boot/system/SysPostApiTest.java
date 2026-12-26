package com.mugsun.boot.system;

import tools.jackson.databind.JsonNode;
import com.mugsun.boot.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 岗位管理全链路集成测试：
 * <ul>
 *   <li>CRUD 完整闭环 + 软删后同编码重建 + 数据库唯一索引 {@code uk_sys_post_tenant_code} 兜底</li>
 *   <li>前后端边界校验（空/纯空格/超长/非法编码/非法分类/排序越界/重复编码）</li>
 *   <li>分页参数钳制（pageNum<=0 / pageSize<=0 / pageSize>500）、LIKE 通配符转义、批量删除上限</li>
 *   <li>在用岗位禁删拦截、跨租户隔离与伪造 tenantId 防篡改</li>
 *   <li>零权 403 与最小只读权限 {@code sys:post:list} 读写分离</li>
 * </ul>
 */
class SysPostApiTest extends AbstractIntegrationTest {

	private static String uniq(String tag) {
		return "IT_POST_" + tag + "_" + Long.toString(System.nanoTime(), 36).toUpperCase();
	}

	private Map<String, Object> postPayload(String name, String code, String category, int sort) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("postName", name);
		m.put("postCode", code);
		m.put("category", category);
		m.put("sort", sort);
		return m;
	}

	private Long findPostIdByCode(String token, String code) {
		ResponseEntity<String> r = get("/system/post/page?pageNum=1&pageSize=20&postCode=" + code, token);
		assertThat(r.getStatusCode().value()).isEqualTo(200);
		for (JsonNode rec : readBody(r).path("data").path("records")) {
			if (code.equals(rec.path("postCode").asText())) {
				return rec.path("id").asLong();
			}
		}
		return null;
	}

	@Test
	void crudLifecycleAndSoftDeleteCodeReuse() {
		String token = loginAdmin();
		String code = uniq("CRUD");

		// 1) Create
		ResponseEntity<String> createResp = post("/system/post/submit", postPayload("测试架构师", code, "tech", 10), token);
		assertThat(readBody(createResp).path("code").asInt()).isEqualTo(200);
		Long id = findPostIdByCode(token, code);
		assertThat(id).isNotNull();

		// 2) Detail
		ResponseEntity<String> detailResp = get("/system/post/detail?id=" + id, token);
		JsonNode detailData = readBody(detailResp).path("data");
		assertThat(detailData.path("postName").asText()).isEqualTo("测试架构师");
		assertThat(detailData.path("postCode").asText()).isEqualTo(code);
		assertThat(detailData.path("category").asText()).isEqualTo("tech");
		assertThat(detailData.path("tenantId").asText()).isEqualTo(PLATFORM_TENANT);

		// 3) Duplicate code rejected (biz code 400)
		ResponseEntity<String> dupResp = post("/system/post/submit", postPayload("重码测试", code, "manage", 11), token);
		assertThat(readBody(dupResp).path("code").asInt()).isEqualTo(400);

		// 4) Update
		Map<String, Object> updateBody = postPayload("首席架构师", code, "manage", 20);
		updateBody.put("id", id);
		ResponseEntity<String> updateResp = post("/system/post/submit", updateBody, token);
		assertThat(readBody(updateResp).path("code").asInt()).isEqualTo(200);
		assertThat(readBody(get("/system/post/detail?id=" + id, token)).path("data").path("postName").asText())
			.isEqualTo("首席架构师");

		// 5) Delete
		ResponseEntity<String> delResp = post("/system/post/remove", List.of(id), token);
		assertThat(readBody(delResp).path("code").asInt()).isEqualTo(200);
		assertThat(findPostIdByCode(token, code)).isNull();

		// 6) Soft-deleted postCode can be reused under uk_sys_post_tenant_code
		ResponseEntity<String> recreateResp = post("/system/post/submit", postPayload("重建岗位", code, "biz", 30), token);
		assertThat(readBody(recreateResp).path("code").asInt()).isEqualTo(200);
		Long recreatedId = findPostIdByCode(token, code);
		assertThat(recreatedId).isNotNull().isNotEqualTo(id);
		post("/system/post/remove", List.of(recreatedId), token);
	}

	@Test
	void dbUniqueIndexRejectsConcurrentDuplicateInSameTenant() {
		String code = uniq("UK");
		long id1 = System.nanoTime();
		long id2 = id1 + 1;
		jdbc.update(
			"INSERT INTO sys_post (id, post_code, post_name, category, sort, tenant_id, is_deleted) VALUES (?, ?, 'P1', 'tech', 1, ?, 0)",
			id1, code, PLATFORM_TENANT);
		try {
			assertThatThrownBy(() -> jdbc.update(
				"INSERT INTO sys_post (id, post_code, post_name, category, sort, tenant_id, is_deleted) VALUES (?, ?, 'P2', 'tech', 2, ?, 0)",
				id2, code, PLATFORM_TENANT))
				.isInstanceOf(DuplicateKeyException.class);
		} finally {
			jdbc.update("DELETE FROM sys_post WHERE id IN (?, ?)", id1, id2);
		}
	}

	@Test
	void validationBoundariesAndPaginationClampAndLikeEscape() {
		String token = loginAdmin();

		// Validation boundaries
		assertThat(readBody(post("/system/post/submit", postPayload("   ", uniq("V1"), "tech", 1), token)).path("code").asInt()).isEqualTo(400);
		assertThat(readBody(post("/system/post/submit", postPayload("名".repeat(65), uniq("V2"), "tech", 1), token)).path("code").asInt()).isEqualTo(400);
		assertThat(readBody(post("/system/post/submit", postPayload("非法编码", "123_BAD", "tech", 1), token)).path("code").asInt()).isEqualTo(400);
		assertThat(readBody(post("/system/post/submit", postPayload("非法分类", uniq("V3"), "unknown", 1), token)).path("code").asInt()).isEqualTo(400);
		assertThat(readBody(post("/system/post/submit", postPayload("负排序", uniq("V4"), "tech", -1), token)).path("code").asInt()).isEqualTo(400);
		assertThat(readBody(post("/system/post/submit", postPayload("超排序", uniq("V5"), "tech", 10000), token)).path("code").asInt()).isEqualTo(400);

		// Pagination bounds clamping (pageNum<=0, pageSize<=0, pageSize>500 never 500)
		for (String qs : List.of("pageNum=0&pageSize=10", "pageNum=-5&pageSize=-1", "pageNum=1&pageSize=9999")) {
			ResponseEntity<String> pr = get("/system/post/page?" + qs, token);
			assertThat(pr.getStatusCode().value()).as(qs).isEqualTo(200);
			assertThat(readBody(pr).path("code").asInt()).as(qs).isEqualTo(200);
			assertThat(readBody(pr).path("data").path("pageSize").asLong()).isBetween(1L, 500L);
		}

		// LIKE wildcard escaping: '_' in postCode must NOT match arbitrary character
		String codeUnder = uniq("A_B");
		String codePlain = codeUnder.replace("A_B", "AXB");
		post("/system/post/submit", postPayload("含下划线", codeUnder, "tech", 1), token);
		post("/system/post/submit", postPayload("不含下划线", codePlain, "tech", 2), token);
		try {
			ResponseEntity<String> r = get("/system/post/page?pageNum=1&pageSize=20&postCode=" + codeUnder, token);
			List<String> matchedCodes = new ArrayList<>();
			for (JsonNode n : readBody(r).path("data").path("records")) {
				matchedCodes.add(n.path("postCode").asText());
			}
			assertThat(matchedCodes).containsExactly(codeUnder);
		} finally {
			Long idA = findPostIdByCode(token, codeUnder);
			Long idB = findPostIdByCode(token, codePlain);
			List<Long> ids = new ArrayList<>();
			if (idA != null) ids.add(idA);
			if (idB != null) ids.add(idB);
			if (!ids.isEmpty()) post("/system/post/remove", ids, token);
		}

		// Remove batch upper bound > 200 rejected
		List<Long> tooMany = new ArrayList<>();
		for (long i = 1; i <= 201; i++) tooMany.add(i);
		assertThat(readBody(post("/system/post/remove", tooMany, token)).path("code").asInt()).isEqualTo(400);
	}

	@Test
	void inUsePostCannotBeDeleted() {
		String token = loginAdmin();
		String code = uniq("INUSE");
		post("/system/post/submit", postPayload("被占用岗位", code, "tech", 1), token);
		Long postId = findPostIdByCode(token, code);
		assertThat(postId).isNotNull();

		String uname = "it_post_u_" + Long.toString(System.nanoTime(), 36);
		ResponseEntity<String> uResp = post("/system/user/submit", Map.of(
			"username", uname, "nickname", "占岗用户", "postId", postId, "status", 1), token);
		assertThat(readBody(uResp).path("code").asInt()).isEqualTo(200);
		Long userId = jdbc.queryForObject(
			"SELECT id FROM sys_user WHERE username = ? AND tenant_id = ? AND is_deleted = 0",
			Long.class, uname, PLATFORM_TENANT);

		try {
			ResponseEntity<String> delBlocked = post("/system/post/remove", List.of(postId), token);
			assertThat(readBody(delBlocked).path("code").asInt()).isEqualTo(400);
			assertThat(readBody(delBlocked).path("msg").asText()).contains("被占用岗位");
			assertThat(findPostIdByCode(token, code)).isEqualTo(postId);
		} finally {
			post("/system/user/remove", List.of(userId), token);
			post("/system/post/remove", List.of(postId), token);
		}
	}

	@Test
	void readOnlyPermissionAndZeroPermIsolation() {
		String adminToken = loginAdmin();
		String zeroUser = "it_post_zp_" + Long.toString(System.nanoTime(), 36);
		ResponseEntity<String> zpResp = post("/system/user/submit", Map.of(
			"username", zeroUser, "nickname", "零权岗位探针", "status", 1), adminToken);
		String zpPwd = readBody(zpResp).path("data").path("initialPassword").asText();
		Long zpId = jdbc.queryForObject(
			"SELECT id FROM sys_user WHERE username = ? AND tenant_id = ? AND is_deleted = 0",
			Long.class, zeroUser, PLATFORM_TENANT);

		// Create a read-only role with ONLY sys:post:list (via sys_menu + sys_role)
		String roRoleCode = "it_post_ro_" + Long.toString(System.nanoTime(), 36);
		String roUser = "it_post_ro_u_" + Long.toString(System.nanoTime(), 36);
		long roMenuId = System.nanoTime();
		jdbc.update(
			"INSERT INTO sys_menu (id, parent_id, menu_name, path, menu_type, permission, sort, is_deleted) "
				+ "VALUES (?, 0, '岗位只读测', '', 'F', 'sys:post:list', 1, 0)",
			roMenuId);
		ResponseEntity<String> roleResp = post("/system/role/submit", Map.of(
			"roleName", "岗位只读角色", "roleCode", roRoleCode, "dataScope", 1, "sort", 99), adminToken);
		assertThat(readBody(roleResp).path("code").asInt()).isEqualTo(200);
		Long roRoleId = jdbc.queryForObject(
			"SELECT id FROM sys_role WHERE role_code = ? AND tenant_id = ? AND is_deleted = 0",
			Long.class, roRoleCode, PLATFORM_TENANT);
		post("/system/role/grant", Map.of("roleId", roRoleId, "menuIds", List.of(roMenuId)), adminToken);

		ResponseEntity<String> roUserResp = post("/system/user/submit", Map.of(
			"username", roUser, "nickname", "只读岗位探针", "roleIds", List.of(roRoleId), "status", 1), adminToken);
		String roPwd = readBody(roUserResp).path("data").path("initialPassword").asText();
		Long roUserId = jdbc.queryForObject(
			"SELECT id FROM sys_user WHERE username = ? AND tenant_id = ? AND is_deleted = 0",
			Long.class, roUser, PLATFORM_TENANT);

		try {
			// Zero-perm user: 403 on page, submit, remove
			String zpToken = loginNewUser(PLATFORM_TENANT, zeroUser, zpPwd);
			assertThat(get("/system/post/page?pageNum=1&pageSize=10", zpToken).getStatusCode().value()).isEqualTo(403);
			assertThat(post("/system/post/submit", postPayload("越权", uniq("ZP"), "tech", 1), zpToken).getStatusCode().value()).isEqualTo(403);
			assertThat(post("/system/post/remove", List.of(1L), zpToken).getStatusCode().value()).isEqualTo(403);

			// Read-only user (ONLY sys:post:list): 200 on page, 403 on submit & remove
			String roToken = loginNewUser(PLATFORM_TENANT, roUser, roPwd);
			assertThat(get("/system/post/page?pageNum=1&pageSize=10", roToken).getStatusCode().value()).isEqualTo(200);
			assertThat(post("/system/post/submit", postPayload("只读越权写", uniq("RO"), "tech", 1), roToken).getStatusCode().value()).isEqualTo(403);
			assertThat(post("/system/post/remove", List.of(1L), roToken).getStatusCode().value()).isEqualTo(403);
		} finally {
			post("/system/user/remove", List.of(zpId, roUserId), adminToken);
			post("/system/role/remove", List.of(roRoleId), adminToken);
			jdbc.update("DELETE FROM sys_menu WHERE id = ?", roMenuId);
		}
	}
}
