package com.mugsun.boot.serial.impl;

import com.mugsun.boot.gen.RuntimeSql;
import com.mugsun.boot.serial.*;
import com.mugsun.boot.serial.entity.SysSerialNumber;
import com.mugsun.boot.support.RedisFixture;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.row.Db;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RedisSerialNumberGeneratorTest {
	private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
	private final org.springframework.jdbc.datasource.embedded.EmbeddedDatabase source =
		new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
	private final JdbcTemplate jdbc = new JdbcTemplate(source);
	private final DataSourceTransactionManager transactions = new DataSourceTransactionManager(source);
	private final SerialSegmentAllocator allocator = new SerialSegmentAllocator(source, transactions);
	private final Clock clock = mock(Clock.class);

	RedisSerialNumberGeneratorTest() {
		jdbc.execute("create table sys_serial_number(code varchar primary key, last_number bigint, "
			+ "last_time timestamp, is_deleted int default 0)");
		jdbc.execute("create table sys_serial_number_segment(serial_code varchar, period_key varchar, "
			+ "max_id bigint not null, step_size int not null, update_time timestamp not null, "
			+ "primary key(serial_code, period_key))");
		jdbc.update("insert into sys_serial_number(code) values ('v1')");
		when(clock.withZone(ZONE)).thenReturn(clock);
		when(clock.getZone()).thenReturn(ZONE);
		at("2024-02-28T23:59:59");
	}

	@AfterEach
	void close() {
		source.shutdown();
	}

	private void at(String time) {
		when(clock.instant()).thenReturn(LocalDateTime.parse(time).atZone(ZONE).toInstant());
	}

	private SerialNumberConfig config() {
		return new SerialNumberConfig(Optional.of(clock), ZONE.getId(), 8);
	}

	private RedisSerialNumberGenerator replica() {
		return new RedisSerialNumberGenerator(allocator, config()) {
			@Override
			protected void persist(GenerateResult result, SerialRuleType type) {
				// 模拟统计延迟：即使展示末值没有回写，已提交号段依然互斥。
			}
		};
	}

	private SerialNumberInfo rule(String type, String pattern) {
		SysSerialNumber row = new SysSerialNumber();
		row.setCode("v1");
		row.setRuleType(type);
		row.setFormat(pattern);
		row.setStepRandomRange(1);
		return SerialNumberInfo.parse(row);
	}

	@ParameterizedTest
	@CsvSource({"DAY,ORDER-[dd]-[nnnn]", "DAY,[yyyy][dd][nn]", "DAY,[mm][dd][nn]",
		"MONTH,ORDER-[mm]-[nnnn]", "MONTH,[yy][nn]", "YEAR,[nnnn]"})
	void requiresCompleteAncestry(String type, String pattern) {
		assertThatThrownBy(() -> rule(type, pattern)).isInstanceOf(ServiceException.class)
			.hasMessageContaining("[yyyy]").hasMessageContaining("[yy]");
	}

	@Test
	void oneClockReadPerBatchAcrossLeapDayAndMidnight() {
		var generator = replica();
		var rule = rule("DAY", "[yyyy][mm][dd]-[nn]");
		assertThat(generator.generate(rule, 2)).containsExactly("20240228-01", "20240228-02");
		at("2024-02-29T00:00");
		assertThat(generator.generate(rule, 1)).containsExactly("20240229-01");
		at("2024-02-29T23:59:59");
		assertThat(generator.generate(rule, 1)).containsExactly("20240229-02");
		at("2024-03-01T00:00");
		assertThat(generator.generate(rule, 1)).containsExactly("20240301-01");
		verify(clock, times(4)).instant();
		assertThat(jdbc.queryForList("select period_key from sys_serial_number_segment", String.class))
			.containsExactlyInAnyOrder("20240228", "20240229", "20240301");
	}

	@ParameterizedTest
	@CsvSource({"MONTH,[yy][mm]-[nn],2412-01,2501-01", "YEAR,[yyyy]-[nn],2024-01,2025-01"})
	void yearEndStartsNewPeriod(String type, String format, String first, String second) {
		var generator = replica();
		var rule = rule(type, format);
		at("2024-12-31T23:59:59");
		assertThat(generator.generate(rule, 1)).containsExactly(first);
		at("2025-01-01T00:00");
		assertThat(generator.generate(rule, 1)).containsExactly(second);
	}

	@Test
	void samePeriodLegacyFloorSurvivesOuterRollbackAndProviderSwitch() {
		jdbc.update("update sys_serial_number set last_number=40, last_time=timestamp '2024-02-28 12:00:00'");
		var rule = rule("DAY", "[yyyy][mm][dd]-[nn]");
		var first = replica();
		new TransactionTemplate(transactions).executeWithoutResult(status -> {
			assertThat(first.generate(rule, 1)).containsExactly("20240228-41");
			status.setRollbackOnly();
		});
		try (var db = mockStatic(Db.class)) {
			var exact = new DbSerialNumberGenerator(allocator, config());
			assertThat(exact.generate(rule, 1)).containsExactly("20240228-49");
		}
		assertThat(first.generate(rule, 1)).containsExactly("20240228-42");
		assertThat(replica().generate(rule, 1)).containsExactly("20240228-50");
		at("2024-02-29T00:00");
		assertThat(replica().generate(rule, 1)).containsExactly("20240229-01");
	}

	@Test
	void noRecordUsesInitialNumberAsFloor() {
		var rule = new SerialNumberInfo("v1", SerialRuleType.NONE, 40, "[nnn]",
			1, 3, "\\[nnn\\]", false, false, false);
		assertThat(replica().generate(rule, 1)).containsExactly("041");
	}

	@Test
	void databaseFailureDoesNotDispense() {
		jdbc.execute("drop table sys_serial_number_segment");
		assertThatThrownBy(() -> replica().generate(rule("NONE", "[nn]"), 1))
			.isInstanceOf(ServiceException.class).hasMessage("单号生成失败，请稍后重试");
	}

	@Test
	void dailyDisplayResetsAndIgnoresLateBatches() {
		var generator = new RedisSerialNumberGenerator(allocator, config());
		var rule = rule("DAY", "[yyyy][mm][dd]-[nn]");
		try (var db = mockStatic(Db.class)) {
			db.when(() -> Db.updateBySql(eq(RuntimeSql.updateSerialLast()), any(Object[].class))).thenAnswer(call ->
				jdbc.update((String) call.getArgument(0), (Object[]) call.getRawArguments()[1]));
			generator.generate(rule, 4);
			assertThat(display()).isEqualTo(4);
			at("2024-02-29T00:00");
			generator.generate(rule, 1);
			assertThat(display()).isEqualTo(1);
			at("2024-02-28T23:59:59");
			generator.generate(rule, 1);
			assertThat(display()).isEqualTo(1);
		}
	}

	private long display() {
		return jdbc.queryForObject("select last_number from sys_serial_number", Long.class);
	}

	@Test
	void concurrentReplicasRedisFlushAndRestartNeverRepeatNumbers() throws Exception {
		var rule = rule("NONE", "[nnnn]");
		var seen = ConcurrentHashMap.<String>newKeySet();
		var barrier = new CyclicBarrier(9);
		var peers = List.of(replica(), replica(), replica(), replica());
		try (var fixture = new RedisFixture(); var workers = Executors.newVirtualThreadPerTaskExecutor()) {
			List<Future<?>> pending = new ArrayList<>();
			for (int i = 0; i < 8; i++) {
				int index = i;
				pending.add(workers.submit(() -> {
					barrier.await(10, TimeUnit.SECONDS);
					for (int phase = 0; phase < 2; phase++) {
						var generator = phase == 0 ? peers.get(index % peers.size()) : replica();
						for (int k = 0; k < 30; k++) {
							for (String number : generator.generate(rule, 3)) {
								assertThat(seen.add(number)).isTrue();
							}
						}
						barrier.await(10, TimeUnit.SECONDS);
						if (phase == 0) barrier.await(10, TimeUnit.SECONDS);
					}
					return null;
				}));
			}
			fixture.redis.opsForValue().set("mugsun:serial:v1", "1");
			barrier.await(10, TimeUnit.SECONDS);
			barrier.await(10, TimeUnit.SECONDS);
			try (var connection = fixture.redis.getConnectionFactory().getConnection()) {
				connection.serverCommands().flushDb();
			}
			assertThat(fixture.redis.hasKey("mugsun:serial:v1")).isFalse();
			barrier.await(10, TimeUnit.SECONDS);
			barrier.await(10, TimeUnit.SECONDS);
			for (var future : pending) future.get(10, TimeUnit.SECONDS);
			assertThat(seen).hasSize(1440);
		}
	}

	@ParameterizedTest
	@CsvSource({"ORDER-[yyyy][mm][dd]-[nnnn],20240229,20240301",
		"ORDER-[yy][mm][dd]-[nnnn],240229,240301",
		"ORDER-[yyyy][MM][dd]-[nnnn],20240229,20240301"})
	void dailyYearFormatsUseBusinessZoneAndRestartAtOne(String pattern, String february, String march) {
		var rule = rule("DAY", pattern);
		var generator = replica();
		when(clock.instant()).thenReturn(Instant.parse("2024-02-29T15:59:59.999Z"),
			Instant.parse("2024-02-29T16:00:00Z"));
		assertThat(generator.generate(rule, 2)).containsExactly("ORDER-" + february + "-0001",
			"ORDER-" + february + "-0002");
		assertThat(generator.generate(rule, 1)).containsExactly("ORDER-" + march + "-0001");
		verify(clock, times(2)).instant();
	}
}
