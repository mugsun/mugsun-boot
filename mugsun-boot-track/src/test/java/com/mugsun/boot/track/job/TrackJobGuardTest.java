package com.mugsun.boot.track.job;

import com.mugsun.core.lock.template.LockTemplate;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;

import javax.sql.DataSource;
import java.lang.reflect.Constructor;
import java.lang.reflect.Parameter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 守卫埋点调度开关：当 {@code mugsun.track.flyway-enabled=false}（且未显式开启 {@code mugsun.track.jobs-enabled}）时，
 * 埋点定时任务 {@code tick()} 直接返回，不碰埋点数据源与分布式锁，杜绝单库/信创部署下 {@code HikariPool-2} 无限重连风暴。
 */
class TrackJobGuardTest {

	@Test
	void defaultConstructorEnablesSchedulingAndDisabledFlagIsHonored() {
		LockTemplate lock = mock(LockTemplate.class);
		assertThat(new TrackJobGuard(lock).isSchedulingDisabled()).isFalse();
		assertThat(new TrackJobGuard(lock, true).isSchedulingDisabled()).isFalse();
		assertThat(new TrackJobGuard(lock, false).isSchedulingDisabled()).isTrue();
	}

	@Test
	void jobsEnabledValueExpressionDefaultsToFlywayEnabled() throws Exception {
		Constructor<TrackJobGuard> ctor = TrackJobGuard.class.getConstructor(LockTemplate.class, boolean.class);
		Parameter second = ctor.getParameters()[1];
		Value value = second.getAnnotation(Value.class);
		assertThat(value).isNotNull();
		assertThat(value.value()).isEqualTo("${mugsun.track.jobs-enabled:${mugsun.track.flyway-enabled:true}}");
	}

	@Test
	void scheduledJobsSkipDataSourceAndLockWhenSchedulingDisabled() {
		LockTemplate lock = mock(LockTemplate.class);
		DataSource dataSource = mock(DataSource.class);
		TrackTimelineIndexBackfillJob backfill = mock(TrackTimelineIndexBackfillJob.class);
		TrackJobGuard disabledGuard = new TrackJobGuard(lock, false);

		new TrackPartitionJob(dataSource, disabledGuard, new SimpleMeterRegistry(), backfill).tick();
		new TrackSessionSettleJob(dataSource, disabledGuard).tick();

		verifyNoInteractions(dataSource, lock, backfill);
	}
}
