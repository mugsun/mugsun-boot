package com.mugsun.boot.holiday;

import com.mugsun.boot.common.tx.JdbcTransactionFixture;
import com.mugsun.boot.holiday.entity.SysHoliday;
import com.mugsun.boot.holiday.mapper.SysHolidayMapper;
import com.mugsun.boot.holiday.service.HolidayService;
import com.mugsun.boot.holiday.service.HolidayYearCache;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class HolidayTransactionTest {

	@Test
	void waitingEditAndDeleteInvalidateTheYearCommittedWhileTheyWaited() throws Exception {
		try (var db = new JdbcTransactionFixture(); var executor = Executors.newSingleThreadExecutor()) {
			var cache = mock(HolidayYearCache.class);
			var service = db.transactional(new HolidayService(db.mapper(SysHolidayMapper.class), cache, db.jdbc.getDataSource()));
			db.jdbc.execute("create table sys_holiday (" + JdbcTransactionFixture.AUDIT
				+ ", holiday_year int, holiday_date date, holiday_name varchar, day_type varchar, remark varchar)");
			db.jdbc.update("insert into sys_holiday(id,holiday_year) values (1,2025),(2,2025)");
			for (long id : List.of(1L, 2L)) {
				reset(cache);
				var waiting = db.tx.execute(status -> {
					db.jdbc.update("update sys_holiday set holiday_year=2026, holiday_date=? where id=?",
						LocalDate.of(2026, 1, (int) id), id);
					var task = executor.submit(() -> {
						if (id == 2L) {
							service.remove(List.of(id, id));
						} else {
							SysHoliday edit = new SysHoliday();
							edit.setId(id);
							edit.setHolidayDate(LocalDate.of(2027, 1, 1));
							edit.setHolidayName("test");
							edit.setDayType(HolidayConstants.TYPE_HOLIDAY);
							service.submit(edit);
						}
					});
					// H2 确认第二个事务已在等行锁，再允许第一个事务提交。
					long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
					while (db.jdbc.queryForObject("select count(*) from information_schema.sessions "
							+ "where blocker_id is not null", Integer.class) == 0) {
						assertThat(task.isDone()).isFalse();
						assertThat(System.nanoTime()).isLessThan(deadline);
						java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
					}
					verifyNoInteractions(cache);
					return task;
				});
				waiting.get(5, TimeUnit.SECONDS);
				verify(cache).evictYear(2026);
				if (id == 1L) {
					verify(cache).evictYear(2027);
				}
				verifyNoMoreInteractions(cache);
			}
		}
	}

	@Test
	void removeCoalescesYearsAndRollbackKeepsCachedRules() throws Exception {
		try (var db = new JdbcTransactionFixture()) {
			var cache = mock(HolidayYearCache.class);
			var service = db.transactional(new HolidayService(db.mapper(SysHolidayMapper.class), cache, db.jdbc.getDataSource()));
			db.jdbc.execute("create table sys_holiday (" + JdbcTransactionFixture.AUDIT
				+ ", holiday_year int, holiday_date date, holiday_name varchar, day_type varchar, remark varchar)");
			db.jdbc.update("insert into sys_holiday(id,holiday_year) values (1,2025),(2,2025),(3,2026)");
			db.tx.executeWithoutResult(status -> {
				service.remove(List.of(1L, 2L, 3L));
				verifyNoInteractions(cache);
				status.setRollbackOnly();
			});
			verifyNoInteractions(cache);
			db.tx.executeWithoutResult(status -> {
				service.remove(List.of(1L, 2L, 3L));
				verifyNoInteractions(cache);
			});
			verify(cache).evictYear(2025);
			verify(cache).evictYear(2026);
			reset(cache);
			db.tx.executeWithoutResult(status -> {
				assertThat(service.initYear(2026)).isPositive();
				verifyNoInteractions(cache);
			});
			verify(cache).evictYear(2026);

			reset(cache);
			Long id = db.jdbc.queryForObject("select min(id) from sys_holiday where is_deleted=0", Long.class);
			SysHoliday edit = new SysHoliday();
			edit.setId(id);
			edit.setHolidayDate(LocalDate.of(2027, 1, 1));
			edit.setHolidayName("test");
			edit.setDayType(HolidayConstants.TYPE_HOLIDAY);
			db.tx.executeWithoutResult(status -> {
				service.submit(edit);
				verifyNoInteractions(cache);
			});
			verify(cache).evictYear(2026);
			verify(cache).evictYear(2027);
		}
	}
}
