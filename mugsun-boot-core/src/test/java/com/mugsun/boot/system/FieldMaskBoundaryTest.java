package com.mugsun.boot.system;

import cn.dev33.satoken.session.SaSession;
import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.app.AppAuthController;
import com.mugsun.boot.app.AppHomeController;
import com.mugsun.boot.app.AppHomeService;
import com.mugsun.boot.app.AppInboxService;
import com.mugsun.boot.app.AppUserReader;
import com.mugsun.boot.app.dto.AppNoticeSummaryVO;
import com.mugsun.boot.auth.spi.AuthAccount;
import com.mugsun.boot.auth.spi.AuthAccountPort;
import com.mugsun.boot.common.constant.FieldMaskConstants;
import com.mugsun.boot.common.crypto.Sm4TestKeys;
import com.mugsun.boot.common.crypto.Sm4Util;
import com.mugsun.boot.common.mask.FieldMaskConfig;
import com.mugsun.boot.common.mask.FieldMaskContext;
import com.mugsun.boot.common.mask.FieldMaskInterceptor;
import com.mugsun.boot.common.tx.JdbcTransactionFixture;
import com.mugsun.boot.log.AuditDiffService;
import com.mugsun.boot.log.AuditService;
import com.mugsun.boot.log.DataRecordEntityListener;
import com.mugsun.boot.log.spi.DataAuditEntry;
import com.mugsun.boot.log.spi.DataAuditSink;
import com.mugsun.boot.support.TestJson;
import com.mugsun.boot.system.controller.SysUserController;
import com.mugsun.boot.system.entity.SysUser;
import com.mugsun.boot.system.service.DictService;
import com.mugsun.boot.system.service.UserAuditSnapshotLoader;
import com.mugsun.boot.system.mapper.SysUserMapper;
import com.mugsun.boot.system.mapper.SysUserRoleMapper;
import com.mugsun.core.web.config.MugsunWebAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 无容器回归：同一条记录经 Flex 读写、Boot 自动装配的 JSON 管道及真实用户详情接口。 */
class FieldMaskBoundaryTest {

	private static final String PHONE = "138" + "0".repeat(4) + "5678";
	private static final String CARD = "2".repeat(18);

	@EnableWebMvc
	static class AppMvc {
	}

	@Test
	void appMeAndHomeApplyTheSamePhonePermissionsThroughRegisteredMvcPaths() {
		var accounts = mock(AuthAccountPort.class);
		when(accounts.findById(7L)).thenReturn(new AuthAccount(7L, "u", "n", "v1", PHONE, null, 1, "t1", 0));
		var reader = new AppUserReader(accounts);
		var home = new AppHomeService(reader, id -> List.of(), mock(AppInboxService.class),
			(viewer, limit) -> new AppNoticeSummaryVO(0, List.of()));
		new WebApplicationContextRunner()
			.withUserConfiguration(AppMvc.class, FieldMaskConfig.class)
			.withBean(AppAuthController.class, () -> new AppAuthController(null, null, null, null,
				reader, null, null, null, null, null, accounts))
			.withBean(AppHomeController.class, () -> new AppHomeController(home))
			.run(ctx -> {
				var json = TestJson.prodJsonMapper();
				ctx.getBean(RequestMappingHandlerAdapter.class)
					.setMessageConverters(List.of(new JacksonJsonHttpMessageConverter(json)));
				var mvc = MockMvcBuilders.webAppContextSetup(ctx).build();
				var logic = StpUtil.getStpLogic();
				var session = mock(SaSession.class);
				try (var stp = mockStatic(StpUtil.class)) {
					stp.when(StpUtil::getStpLogic).thenReturn(logic);
					stp.when(StpUtil::isLogin).thenReturn(true);
					stp.when(StpUtil::getLoginIdAsLong).thenReturn(7L);
					stp.when(StpUtil::getSession).thenReturn(session);
					record Tier(List<String> permissions, String phone) {}
					String view = FieldMaskConstants.PERM_USER_PHONE;
					for (var tier : List.of(new Tier(List.of(), null), new Tier(List.of(view), "138****5678"),
							new Tier(List.of(view, FieldMaskConstants.PERM_USER_PHONE_PLAIN), PHONE))) {
						stp.when(StpUtil::getPermissionList).thenReturn(tier.permissions());
						assertThat(reader.me().phone()).isEqualTo(tier.phone());
						for (String path : List.of("/app/auth/me", "/app/home")) {
							var response = mvc.perform(get(path)).andExpect(status().isOk()).andReturn().getResponse();
							var data = json.readTree(response.getContentAsByteArray()).path("data");
							var user = path.equals("/app/home") ? data.path("user") : data;
							assertThat(user.path("phone")).as(path).isEqualTo(json.valueToTree(tier.phone()));
							assertThat(FieldMaskContext.current()).isNull();
						}
					}
				}
			});
	}

	@Test
	void readsAndUpdatesNeverApplyDisplayPermissions(@TempDir Path home) throws Exception {
		Sm4TestKeys.useIntegrationKey();
		try (var db = new JdbcTransactionFixture()) {
			db.jdbc.execute("create table sys_user (" + JdbcTransactionFixture.AUDIT + """
				, username varchar, password varchar, nickname varchar, real_name varchar, sex int,
				birthday date, avatar varchar, code varchar, leader_id bigint, is_leader int, status int,
				dept_id bigint, post_id bigint, tenant_id varchar, email varchar, phone varchar, id_card varchar,
				id_card_hash varchar, id_card_bidx varchar, phone_hash varchar, phone_bidx varchar,
				must_change_password int, session_epoch bigint default 1 not null)
				""");
			db.jdbc.update("insert into sys_user(id, username, phone, id_card) values(7, 'u', ?, ?)",
				PHONE, Sm4Util.encryptGcm(CARD));
			var mapper = db.mapper(SysUserMapper.class);
			assertThat(FieldMaskContext.current()).isNull();
			assertThat(mapper.selectOneById(7L).getPhone()).isEqualTo(PHONE);
			verifyAuditBeforeImage(mapper);
			try {
				FieldMaskContext.resolve(List.of(FieldMaskConstants.PERM_USER_PHONE));
				var user = mapper.selectOneById(7L);
				assertThat(user.getPhone()).isEqualTo(PHONE);
				assertThat(user.getIdCard()).isEqualTo(CARD);
				user.setNickname("v1");
				assertThat(mapper.incrementSessionEpoch(7L)).isOne();
				user.sanitizeForUpdate();
				assertThat(mapper.update(user)).isOne();
				assertThat(mapper.sessionEpoch(7L)).isEqualTo(2);
			} finally {
				FieldMaskContext.clear();
			}
			assertThat(db.jdbc.queryForObject("select phone from sys_user where id=7", String.class)).isEqualTo(PHONE);
			assertThat(db.jdbc.queryForObject("select id_card from sys_user where id=7", String.class))
				.startsWith("gcm:").doesNotContain(CARD);
			assertThat(mapper.selectOneById(7L).getIdCard()).isEqualTo(CARD);
			new WebApplicationContextRunner()
				.withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class, MugsunWebAutoConfiguration.class))
				.withPropertyValues("mugsun.home=" + home)
				.run(ctx -> verifyHttp(mapper, ctx.getBean(JsonMapper.class)));
		}
	}

	private static void verifyAuditBeforeImage(SysUserMapper mapper) {
		var sink = mock(DataAuditSink.class);
		var diff = new AuditDiffService(mock(DictService.class));
		var audit = new AuditService(sink, TestJson.prodJsonMapper(), diff);
		var listener = new DataRecordEntityListener(audit, diff, List.of(new UserAuditSnapshotLoader(mapper)));
		var patch = new SysUser();
		patch.setId(7L);
		patch.setNickname("v2");
		listener.onUpdate(patch);
		var entry = org.mockito.ArgumentCaptor.forClass(DataAuditEntry.class);
		org.mockito.Mockito.verify(sink).record(entry.capture());
		assertThat(entry.getValue().beforeData()).contains("222***********2222").doesNotContain(CARD, "gcm:");
		assertThat(entry.getValue().afterData()).contains("222***********2222").doesNotContain(CARD, "gcm:");
		assertThat(entry.getValue().changeContent()).doesNotContain("身份证", CARD, "gcm:");
	}

	private static void verifyHttp(SysUserMapper mapper, JsonMapper json) throws Exception {
		var controller = new SysUserController(mapper, null, null, mock(SysUserRoleMapper.class),
			null, null, null, null, null, null, null, null, null, null);
		var mvc = MockMvcBuilders.standaloneSetup(controller)
			.setMessageConverters(new JacksonJsonHttpMessageConverter(json))
			.addInterceptors(new FieldMaskInterceptor()).build();
		var logic = StpUtil.getStpLogic();
		try (var stp = mockStatic(StpUtil.class)) {
			stp.when(StpUtil::getStpLogic).thenReturn(logic);
			stp.when(StpUtil::isLogin).thenReturn(true);
			for (var permissions : List.of(List.of("*"), List.of(FieldMaskConstants.PERM_USER_PHONE),
					List.<String>of())) {
				stp.when(StpUtil::getPermissionList).thenReturn(permissions);
				var response = mvc.perform(get("/system/user/detail").param("id", "7"))
					.andExpect(status().isOk()).andReturn().getResponse();
				var data = json.readTree(response.getContentAsByteArray()).path("data");
				if (permissions.contains("*")) {
					assertThat(data.path("phone").asString()).isEqualTo(PHONE);
					assertThat(data.path("idCard").asString()).isEqualTo(CARD);
				} else {
					assertThat(data.path("idCard").isNull()).isTrue();
					if (permissions.isEmpty()) {
						assertThat(data.path("phone").isNull()).isTrue();
					} else {
						assertThat(data.path("phone").asString()).isEqualTo("138****5678");
					}
				}
				assertThat(FieldMaskContext.current()).isNull();
			}
		}
	}
}
