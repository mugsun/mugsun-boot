package com.mugsun.boot.system;

import com.mugsun.boot.app.AppNoticeService;
import com.mugsun.boot.common.tx.JdbcTransactionFixture;
import com.mugsun.boot.gen.DbDialects;
import com.mugsun.boot.gen.SqlDialect;
import com.mugsun.boot.system.controller.SysNoticeController;
import com.mugsun.boot.system.entity.SysNotice;
import com.mugsun.boot.system.mapper.SysNoticeMapper;
import com.mugsun.boot.system.service.NoticeReadService;
import com.mugsun.boot.system.service.NoticeViewer;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class NoticeReadTransactionTest {

	@Test
	void concurrentWebAndAppReadsShareOneRowAndFailedInsertRollsBackPv() throws Exception {
		try (var db = new JdbcTransactionFixture()) {
			db.jdbc.execute("create table sys_notice (id bigint primary key, is_deleted int, view_pv int, view_uv int)");
			db.jdbc.execute("insert into sys_notice values (8, 0, 0, 0)");
			db.jdbc.execute("create table sys_notice_read (" + JdbcTransactionFixture.AUDIT
				+ ", notice_id bigint, user_id bigint check (user_id > 0), read_count int, first_time timestamp,"
				+ " last_time timestamp, unique (notice_id, user_id))");
			SysNoticeMapper mapper = mock(SysNoticeMapper.class);
			SysNotice notice = new SysNotice();
			notice.setAllVisible(1);
			when(mapper.selectOneById(8L)).thenReturn(notice);
			var service = db.transactional(new NoticeReadService(mapper, null, null, null, db.jdbc.getDataSource()));
			var web = new SysNoticeController(mapper, null, null, null, null, service);
			var app = new AppNoticeService(service);
			var start = new CyclicBarrier(2);
			try (var pool = Executors.newFixedThreadPool(2)) {
				var a = pool.submit(() -> read(start, () -> web.read(8L)));
				var b = pool.submit(() -> read(start, () -> app.readNotice(8L)));
				a.get(15, TimeUnit.SECONDS);
				b.get(15, TimeUnit.SECONDS);
			}
			assertThat(db.jdbc.queryForObject("select read_count from sys_notice_read", Integer.class)).isEqualTo(2);
			try (var dialect = mockStatic(DbDialects.class)) {
				dialect.when(DbDialects::current).thenReturn(SqlDialect.MYSQL);
				assertThatThrownBy(() -> service.markRead(new NoticeViewer(-1L, false), 8L))
					.isInstanceOf(DataIntegrityViolationException.class);
			}
			assertThat(db.jdbc.queryForObject("select view_pv from sys_notice", Integer.class)).isEqualTo(2);
			assertThat(db.jdbc.queryForObject("select view_uv from sys_notice", Integer.class)).isEqualTo(1);
		}
	}

	private static Void read(CyclicBarrier start, Runnable action) throws Exception {
		var viewer = new NoticeViewer(7L, false);
		try (var login = mockStatic(NoticeViewer.class); var dialect = mockStatic(DbDialects.class)) {
			login.when(NoticeViewer::ofLogin).thenReturn(viewer);
			dialect.when(DbDialects::current).thenReturn(SqlDialect.MYSQL);
			start.await(10, TimeUnit.SECONDS);
			action.run();
			return null;
		}
	}
}
