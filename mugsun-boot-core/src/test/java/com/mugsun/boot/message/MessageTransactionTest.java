package com.mugsun.boot.message;

import cn.dev33.satoken.stp.StpUtil;
import com.mugsun.boot.common.tx.JdbcTransactionFixture;
import com.mugsun.boot.message.mapper.SysMessageMapper;
import com.mugsun.boot.message.mapper.SysMessageUserMapper;
import com.mugsun.boot.notify.NotifyTemplateRenderer;
import com.mugsun.boot.system.spi.OrgDirectoryPort;
import com.mugsun.boot.system.spi.UserProfile;
import com.mugsun.boot.websocket.WsMessageSender;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class MessageTransactionTest {

	@Test
	void secondRecipientFailureRollsBackBodyAndFirstRecipientAndSuppressesPush() throws Exception {
		try (var db = new JdbcTransactionFixture()) {
			db.jdbc.execute("create table sys_message (" + JdbcTransactionFixture.AUDIT
				+ ", title varchar, content varchar, msg_type varchar, sender_id bigint)");
			db.jdbc.execute("create table sys_message_user (" + JdbcTransactionFixture.AUDIT
				+ ", message_id bigint not null, user_id bigint check(user_id > 0), is_read int, read_time timestamp)");
			WsMessageSender push = mock(WsMessageSender.class);
			var directory = mock(OrgDirectoryPort.class);
			when(directory.findUsersByIds(any())).thenReturn(Map.of(1L, mock(UserProfile.class), -1L, mock(UserProfile.class)));
			var service = db.transactional(new MessageService(db.mapper(SysMessageMapper.class),
				db.mapper(SysMessageUserMapper.class), null, push, new NotifyTemplateRenderer(), directory));
			try (var login = mockStatic(StpUtil.class)) {
				login.when(StpUtil::getLoginIdAsLong).thenReturn(9L);
				MessageSendDTO dto = new MessageSendDTO();
				dto.setTitle("test");
				dto.setContent("body");
				dto.setRecipientIds(List.of(1L, -1L));
				assertThatThrownBy(() -> service.send(dto)).isInstanceOf(DataIntegrityViolationException.class);
			}
			assertThatThrownBy(() -> service.sendSystem("test", "body", "system", List.of(1L, -1L)))
				.isInstanceOf(DataIntegrityViolationException.class);
			assertThat(db.jdbc.queryForObject("select count(*) from sys_message", Integer.class)).isZero();
			assertThat(db.jdbc.queryForObject("select count(*) from sys_message_user", Integer.class)).isZero();
			verifyNoInteractions(push);

			db.tx.executeWithoutResult(status -> {
				service.sendSystem("test", "body", "system", List.of(1L, 2L));
				verifyNoInteractions(push);
			});
			verify(push).sendToUsers(eq(List.of(1L, 2L)), any());
			assertThat(db.jdbc.queryForObject("select count(*) from sys_message_user", Integer.class)).isEqualTo(2);
		}
	}
}
