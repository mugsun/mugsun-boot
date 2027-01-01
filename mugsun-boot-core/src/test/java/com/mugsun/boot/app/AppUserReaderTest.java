package com.mugsun.boot.app;

import cn.dev33.satoken.session.SaSession;
import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.auth.AuthController;
import com.mugsun.boot.auth.spi.AuthAccount;
import com.mugsun.boot.auth.spi.AuthAccountPort;
import com.mugsun.boot.common.constant.FieldMaskConstants;
import com.mugsun.boot.common.mask.FieldMaskContext;
import com.mugsun.boot.common.module.AiModuleStatus;
import com.mugsun.boot.common.module.GisModuleStatus;
import com.mugsun.boot.common.module.TrackModuleStatus;
import com.mugsun.boot.security.SecurityPolicyService;
import com.mugsun.boot.support.TestJson;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.boot.tenant.TenantValidator;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class AppUserReaderTest {

	private static final String PHONE = "1" + "0".repeat(10);
	private final AuthAccountPort accounts = mock(AuthAccountPort.class);
	private final AppUserReader reader = new AppUserReader(accounts);

	@Test
	void meUsesSessionTenantAndRealPermissionsAndMasksPhone() {
		when(accounts.findById(7L)).thenReturn(new AuthAccount(7L, "u", "  ", "v1", PHONE, null, 1, "000000", 0));
		when(accounts.findAvatarById(7L)).thenReturn("/avatar/a");
		var session = mock(SaSession.class);
		when(session.get(TenantContext.TENANT_SESSION_KEY)).thenReturn("000000");
		when(session.get(TenantContext.SWITCH_KEY)).thenReturn("t1");
		var logic = StpUtil.getStpLogic();
		try (var stp = mockStatic(StpUtil.class)) {
			stp.when(StpUtil::getStpLogic).thenReturn(logic);
			stp.when(StpUtil::getLoginIdAsLong).thenReturn(7L);
			stp.when(StpUtil::getSession).thenReturn(session);
			stp.when(StpUtil::isLogin).thenReturn(true);
			stp.when(StpUtil::getRoleList).thenReturn(List.of("admin"));
			var permissions = List.of(FieldMaskConstants.PERM_USER_PHONE, "task:read");
			stp.when(StpUtil::getPermissionList).thenReturn(permissions);

			var me = reader.me();
			assertThat(me.roles()).containsExactly("admin", "R_SUPER", "R_ADMIN");
			assertThat(me.permissions()).isEqualTo(permissions);
			assertThat(me.avatar()).isEqualTo("/avatar/a");
			assertThat(me.phone()).isEqualTo("100****0000");
			assertThat(me.tenantId()).isEqualTo("t1");
			var mapper = TestJson.prodJsonMapper();
			var json = mapper.valueToTree(me);
			assertThat(json.path("phone").isNull()).isTrue();
			try {
				FieldMaskContext.resolve(permissions);
				assertThat(mapper.valueToTree(me).path("phone").asString()).isEqualTo("100****0000");
			} finally {
				FieldMaskContext.clear();
			}
			assertThat(json.path("userId").asLong()).isEqualTo(7L);
			assertThat(json.path("userName").asString()).isEqualTo("u");
			assertThat(json.path("nickName").asString()).isEqualTo("u");
			assertThat(json.toString()).doesNotContain(PHONE);

			var web = new AuthController(accounts, null, null, null, mock(SecurityPolicyService.class), null,
				null, null, null, mock(TenantValidator.class), null, null, null, null, mock(GisModuleStatus.class),
				mock(TrackModuleStatus.class), mock(AiModuleStatus.class), null, null, null);
			assertThat(web.info().getData()).containsEntry("phone", me.phone()).containsEntry("roles", me.roles())
				.containsEntry("buttons", me.permissions()).containsEntry("tenantId", me.tenantId());
		}
	}

	@Test
	void phoneHiddenWithoutViewPermissionAndPlainOnlyWithBothGrants() {
		when(accounts.findById(7L)).thenReturn(new AuthAccount(7L, "u", "n", "v1", PHONE, null, 1, "t2", 0));
		var logic = StpUtil.getStpLogic();
		try (var stp = mockStatic(StpUtil.class)) {
			stp.when(StpUtil::getStpLogic).thenReturn(logic);
			stp.when(StpUtil::getLoginIdAsLong).thenReturn(7L);
			stp.when(StpUtil::getRoleList).thenReturn(List.of("admin"));
			stp.when(StpUtil::getPermissionList).thenReturn(List.of(FieldMaskConstants.PERM_USER_PHONE_PLAIN));
			var me = reader.me();
			assertThat(me.phone()).isNull();
			assertThat(me.tenantId()).isEqualTo("t2");
			assertThat(me.roles()).containsExactly("admin", "R_ADMIN");
			stp.when(StpUtil::getPermissionList).thenReturn(List.of(
				FieldMaskConstants.PERM_USER_PHONE, FieldMaskConstants.PERM_USER_PHONE_PLAIN));
			var plain = reader.me();
			assertThat(plain.phone()).isEqualTo(PHONE);
			var mapper = TestJson.prodJsonMapper();
			assertThat(mapper.valueToTree(plain).path("phone").isNull()).isTrue();
			try {
				FieldMaskContext.resolve(plain.permissions());
				assertThat(mapper.valueToTree(plain).path("phone").asString()).isEqualTo(PHONE);
			} finally {
				FieldMaskContext.clear();
			}
		}
	}
}
