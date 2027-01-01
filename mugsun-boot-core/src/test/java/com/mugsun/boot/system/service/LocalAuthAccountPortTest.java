package com.mugsun.boot.system.service;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.app.AppAuthController;
import com.mugsun.boot.auth.AccountCancellationService;
import com.mugsun.boot.auth.AccountDeleteProperties;
import com.mugsun.boot.auth.AuthLoginService;
import com.mugsun.boot.auth.spi.AuthAccount;
import com.mugsun.boot.captcha.CaptchaGate;
import com.mugsun.boot.common.crypto.BlindIndexService;
import com.mugsun.boot.common.mask.FieldMaskContext;
import com.mugsun.boot.common.sms.SmsGateway;
import com.mugsun.boot.security.SecurityPolicyService;
import com.mugsun.boot.security.spi.PermissionLookupPort;
import com.mugsun.boot.system.entity.SysUser;
import com.mugsun.boot.system.mapper.SysRoleMapper;
import com.mugsun.boot.system.mapper.SysUserMapper;
import com.mugsun.boot.system.mapper.SysUserRoleMapper;
import com.mugsun.boot.websocket.WsMessageSender;
import com.mybatisflex.core.query.QueryWrapper;
import com.mybatisflex.core.row.Db;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B1 回归：第三方登录自助建号必须给 is_leader 显式赋值。
 * sys_user.is_leader 非空、ORM insert 写显式 NULL 会撞约束整单失败；
 * createSocialUser 曾漏赋该字段，导致模拟第三方登录新建用户必失败。
 */
class LocalAuthAccountPortTest {

	private static final String PHONE = "v1";

	private SysUser mappedUser() {
		SysUser user = new SysUser();
		user.setId(7L);
		user.setUsername("u");
		user.setTenantId("t1");
		user.setPhone(PHONE);
		return user;
	}

	@Test
	void authAndOrdinaryQueriesBothReturnStoredValuesWithoutMaskContext() {
		assertThat(FieldMaskContext.current()).isNull();
		var mapper = mock(SysUserMapper.class);
		when(mapper.selectOneById(7L)).thenAnswer(inv -> mappedUser());
		when(mapper.selectOneByQuery(any(QueryWrapper.class))).thenAnswer(inv -> mappedUser());
		when(mapper.selectListByQuery(any(QueryWrapper.class))).thenAnswer(inv -> List.of(mappedUser()));
		var port = new LocalAuthAccountPort(mapper, mock(SysRoleMapper.class), mock(SysUserRoleMapper.class), mock(BlindIndexService.class));
		assertThat(mapper.selectOneById(7L).getPhone()).isEqualTo(PHONE);
		assertThat(port.findById(7L).phone()).isEqualTo(PHONE);
		assertThat(port.findByTenantAndPhone("t1", PHONE).phone()).isEqualTo(PHONE);
		assertThat(port.findByTenantAndUsername("t1", "u").phone()).isEqualTo(PHONE);
		assertThat(port.findLatestByPhone(PHONE).phone()).isEqualTo(PHONE);
		assertThat(port.findByIdsIgnoreTenant(List.of(7L)).get(7L).phone()).isEqualTo(PHONE);
		assertThat(mapper.selectOneById(7L).getPhone()).isEqualTo(PHONE);
	}

	@Test
	void boundPhoneWorksFromCancelSmsThroughAnonymizationWithNoMaskContext() {
		var mapper = mock(SysUserMapper.class);
		when(mapper.selectOneById(7L)).thenAnswer(inv -> mappedUser());
		var port = new LocalAuthAccountPort(mapper, mock(SysRoleMapper.class), mock(SysUserRoleMapper.class), mock(BlindIndexService.class));
		port.setEvents(mock(org.springframework.context.ApplicationEventPublisher.class));
		var sms = mock(SmsGateway.class);
		when(sms.verifyCode(PHONE, "v2", SmsGateway.PURPOSE_CANCEL)).thenReturn(true);
		var encoder = mock(PasswordEncoder.class);
		when(encoder.encode(anyString())).thenReturn("v3");
		var properties = new AccountDeleteProperties();
		properties.setRequireVerify(true);
		var login = mock(AuthLoginService.class);
		var social = mock(SocialService.class);
		var cancellation = new AccountCancellationService(properties, port, mock(PermissionLookupPort.class),
			social, encoder, mock(SecurityPolicyService.class), login, sms, mock(WsMessageSender.class), false);
		var controller = new AppAuthController(null, login, null, null, null, null,
			mock(CaptchaGate.class), sms, null, cancellation, port);
		try (var stp = mockStatic(StpUtil.class); var db = mockStatic(Db.class)) {
			stp.when(StpUtil::getLoginIdAsLong).thenReturn(7L);
			db.when(() -> Db.updateBySql(anyString(), any(Object[].class))).thenReturn(1);
			assertThat(controller.smsCode(Map.of("purpose", "cancel"),
				new MockHttpServletRequest("POST", "/app/auth/sms-code")).isSuccess()).isTrue();
			verify(sms).sendCode(PHONE, SmsGateway.PURPOSE_CANCEL);
			assertThat(controller.deleteAccount(Map.of("smsCode", "v2"),
				new MockHttpServletRequest("POST", "/app/auth/account/delete")).isSuccess()).isTrue();
			verify(sms).verifyCode(PHONE, "v2", SmsGateway.PURPOSE_CANCEL);
			var sql = ArgumentCaptor.forClass(String.class);
			db.verify(() -> Db.updateBySql(sql.capture(), any(Object[].class)));
			assertThat(sql.getValue()).contains("phone_hash = NULL", "phone_bidx = NULL",
				"id_card_hash = NULL", "id_card_bidx = NULL", "WHERE id = ? AND is_deleted = 0");
			verify(social).purgeAllOauthBindings(7L);
			stp.verify(() -> StpUtil.kickout(7L));
			assertThat(FieldMaskContext.current()).isNull();
		}
	}

	@Test
	void nicknameAndPasswordUseIndependentSelectivePatches() {
		var mapper = mock(SysUserMapper.class);
		var port = new LocalAuthAccountPort(mapper, null, null, mock(BlindIndexService.class));
		when(mapper.update(any(SysUser.class))).thenReturn(1, 1, 0);
		assertThat(port.updateNickname(7L, "v1")).isTrue();
		port.updatePassword(7L, "v2", 1);
		assertThat(port.updateNickname(8L, "v1")).isFalse();
		var patch = ArgumentCaptor.forClass(SysUser.class);
		verify(mapper, org.mockito.Mockito.times(3)).update(patch.capture());
		var changed = patch.getAllValues();
		assertThat(changed.getFirst().getNickname()).isEqualTo("v1");
		assertThat(changed.getFirst().getPassword()).isNull();
		assertThat(changed.getFirst().getMustChangePassword()).isNull();
		assertThat(changed.get(1).getNickname()).isNull();
		assertThat(changed.get(1).getPassword()).isEqualTo("v2");
		assertThat(changed.get(1).getMustChangePassword()).isOne();
		assertThat(changed).extracting(SysUser::getId).containsExactly(7L, 7L, 8L);
		assertThat(changed).allSatisfy(user -> {
			assertThat(user.getPhone()).isNull();
			assertThat(user.getIdCard()).isNull();
			assertThat(user.getPhoneHash()).isNull();
			assertThat(user.getPhoneBidx()).isNull();
		});
		org.mockito.Mockito.verifyNoMoreInteractions(mapper);
	}

	@Test
	void phoneAndBothIndexesUseOneConditionalWrite() {
		var indexes = mock(BlindIndexService.class);
		when(indexes.exactHash("v1")).thenReturn("h");
		when(indexes.ngramBlindIndex("v1", 3)).thenReturn("b");
		var port = new LocalAuthAccountPort(null, null, null, indexes);
		try (var db = mockStatic(Db.class)) {
			db.when(() -> Db.updateBySql(anyString(), any(Object[].class))).thenReturn(1, 0);
			assertThat(port.bindPhoneIfEmpty(7L, " v1 ")).isTrue();
			assertThat(port.bindPhoneIfEmpty(7L, "v1")).isFalse();
			var sql = ArgumentCaptor.forClass(String.class);
			var args = ArgumentCaptor.forClass(Object[].class);
			db.verify(() -> Db.updateBySql(sql.capture(), args.capture()), org.mockito.Mockito.times(2));
			assertThat(sql.getAllValues()).allSatisfy(value -> assertThat(value)
				.contains("SET phone = ?, phone_hash = ?, phone_bidx = ?",
					"WHERE id = ? AND is_deleted = 0 AND (phone IS NULL OR phone = '')"));
			assertThat(args.getAllValues()).allSatisfy(values ->
				assertThat(values).hasSize(5).startsWith("v1", "h", "b").endsWith(7L));
		}
	}

	@Test
	void createSocialUserAssignsLeaderFlagAndDefaults() {
		SysUserMapper userMapper = mock(SysUserMapper.class);
		LocalAuthAccountPort port = new LocalAuthAccountPort(
			userMapper, mock(SysRoleMapper.class), mock(SysUserRoleMapper.class), mock(BlindIndexService.class));

		AuthAccount account = port.createSocialUser("000000", "mock_open-1", "模拟用户", "encoded-pwd");

		ArgumentCaptor<SysUser> captor = ArgumentCaptor.forClass(SysUser.class);
		verify(userMapper).insert(captor.capture());
		SysUser saved = captor.getValue();
		assertThat(saved.getIsLeader()).as("is_leader 必须显式赋 0（非空列，漏赋撞约束）").isEqualTo(0);
		assertThat(saved.getStatus()).isEqualTo(1);
		assertThat(saved.getMustChangePassword()).isEqualTo(0);
		assertThat(saved.getUsername()).isEqualTo("mock_open-1");
		assertThat(saved.getTenantId()).isEqualTo("000000");
		assertThat(account.username()).isEqualTo("mock_open-1");
	}

	@Test
	void registerUserWithRoleKeepsLeaderFlagDefault() {
		SysUserMapper userMapper = mock(SysUserMapper.class);
		LocalAuthAccountPort port = new LocalAuthAccountPort(
			userMapper, mock(SysRoleMapper.class), mock(SysUserRoleMapper.class), mock(BlindIndexService.class));

		port.registerUserWithRole("000000", "tester1", "测试用户", "encoded-pwd", null, null);

		ArgumentCaptor<SysUser> captor = ArgumentCaptor.forClass(SysUser.class);
		verify(userMapper).insert(captor.capture());
		assertThat(captor.getValue().getIsLeader()).isEqualTo(0);
	}
}
