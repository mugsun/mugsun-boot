package com.mugsun.boot.track;

import com.mugsun.boot.track.mapper.TrackAppMapper;
import com.mugsun.boot.track.mapper.TrackEventDefMapper;
import com.mugsun.boot.track.mapper.TrackVisualRuleMapper;
import com.mybatisflex.core.query.QueryWrapper;
import org.junit.jupiter.api.Test;
import com.mugsun.boot.cache.ReplicaInvalidations;
import com.mugsun.boot.common.tx.JdbcTransactionFixture;
import com.mugsun.boot.track.entity.TrackApp;
import com.mugsun.boot.track.entity.TrackEventDef;
import com.mugsun.boot.track.entity.TrackVisualRule;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;
import static org.mockito.ArgumentMatchers.anyString;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class TrackLookupCacheTest {

	@Test
	void negativeEntriesAreReusedAndExplicitlyInvalidated() {
		var apps = mock(TrackAppMapper.class);
		var events = mock(TrackEventDefMapper.class);
		var rules = mock(TrackVisualRuleMapper.class);
		var appService = new TrackAppService(apps);
		var eventService = new TrackEventDefService(events);
		var ruleService = new TrackVisualRuleService(rules);
		for (int i = 0; i < 2; i++) {
			assertThat(appService.findByAppKey("a")).isEmpty();
			assertThat(eventService.isDisabled("a", "v1")).isFalse();
			assertThat(ruleService.enabledRules("a")).isEmpty();
		}
		verify(apps).selectOneByQuery(any(QueryWrapper.class));
		verify(events).selectOneByQuery(any(QueryWrapper.class));
		verify(rules).selectListByQuery(any(QueryWrapper.class));
		appService.evict("a");
		eventService.evict("a", "v1");
		ruleService.evict("a");
		appService.findByAppKey("a");
		eventService.isDisabled("a", "v1");
		ruleService.enabledRules("a");
		verify(apps, times(2)).selectOneByQuery(any(QueryWrapper.class));
		verify(events, times(2)).selectOneByQuery(any(QueryWrapper.class));
		verify(rules, times(2)).selectListByQuery(any(QueryWrapper.class));
	}

	@Test
	void committedChangesTravelToOtherNodesAndReconnectEvictsAllEntries() throws Exception {
		var wire = mock(StringRedisTemplate.class);
		var local = new ReplicaInvalidations(Optional.of(wire), false);
		var peer = ReplicaInvalidations.local();
		when(wire.convertAndSend(anyString(), anyString())).thenAnswer(inv -> {
			var message = mock(Message.class);
			when(message.getBody()).thenReturn(inv.<String>getArgument(1).getBytes(StandardCharsets.UTF_8));
			peer.onMessage(message, null);
			return 1L;
		});
		var apps = mock(TrackAppMapper.class);
		var events = mock(TrackEventDefMapper.class);
		var rules = mock(TrackVisualRuleMapper.class);
		var publisher = new TrackAppService(apps, local);
		var defs = new TrackEventDefService(events, local);
		var visuals = new TrackVisualRuleService(rules, local);
		var receiver = new TrackAppService(apps, peer);
		var peerDefs = new TrackEventDefService(events, peer);
		var peerRules = new TrackVisualRuleService(rules, peer);
		var app = new TrackApp();
		app.setEnabled(1);
		var def = new TrackEventDef();
		def.setStatus(0);
		var rule = new TrackVisualRule();
		rule.setEventName("v1");
		Runnable change = () -> {
			publisher.evict("s1");
			defs.evict("s1", "v1");
			visuals.evict("s1");
		};
		assertThat(receiver.findCollectable("s1")).isEmpty();
		assertThat(peerDefs.isDisabled("s1", "v1")).isFalse();
		assertThat(peerRules.enabledRules("s1")).isEmpty();
		when(apps.selectOneByQuery(any(QueryWrapper.class))).thenReturn(app);
		when(events.selectOneByQuery(any(QueryWrapper.class))).thenReturn(def);
		when(rules.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(rule));
		try (var db = new JdbcTransactionFixture()) {
			db.tx.executeWithoutResult(status -> {
				change.run();
				status.setRollbackOnly();
			});
			db.tx.executeWithoutResult(status -> {
				change.run();
				verify(wire, never()).convertAndSend(anyString(), anyString());
				assertThat(receiver.findCollectable("s1")).isEmpty();
				assertThat(peerDefs.isDisabled("s1", "v1")).isFalse();
				assertThat(peerRules.enabledRules("s1")).isEmpty();
			});
		}
		verify(wire, times(3)).convertAndSend(anyString(), anyString());
		for (int round = 0; round < 2; round++) {
			assertThat(receiver.findCollectable("s1")).contains(app);
			assertThat(peerDefs.isDisabled("s1", "v1")).isTrue();
			assertThat(peerRules.enabledRules("s1")).hasSize(1);
			if (round == 0) change.run();
		}
		assertThat(receiver.findCollectable("v1")).contains(app);
		when(apps.selectOneByQuery(any(QueryWrapper.class))).thenReturn(null);
		when(events.selectOneByQuery(any(QueryWrapper.class))).thenReturn(null);
		when(rules.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of());
		peer.onChannelSubscribed(new byte[0], 1);
		assertThat(receiver.findCollectable("s1")).isEmpty();
		assertThat(receiver.findCollectable("v1")).isEmpty();
		assertThat(peerDefs.isDisabled("s1", "v1")).isFalse();
		assertThat(peerRules.enabledRules("s1")).isEmpty();
		verify(apps, times(6)).selectOneByQuery(any(QueryWrapper.class));
		verify(events, times(4)).selectOneByQuery(any(QueryWrapper.class));
		verify(rules, times(4)).selectListByQuery(any(QueryWrapper.class));

		// 断连时的新增也要在重新订阅后可见，包含尚未存在的应用和空规则。
		when(apps.selectOneByQuery(any(QueryWrapper.class))).thenReturn(app);
		when(events.selectOneByQuery(any(QueryWrapper.class))).thenReturn(def);
		when(rules.selectListByQuery(any(QueryWrapper.class))).thenReturn(List.of(rule));
		assertThat(receiver.findCollectable("s1")).isEmpty();
		assertThat(peerDefs.isDisabled("s1", "v1")).isFalse();
		assertThat(peerRules.enabledRules("s1")).isEmpty();
		peer.onChannelSubscribed(new byte[0], 1);
		assertThat(receiver.findCollectable("s1")).contains(app);
		assertThat(peerDefs.isDisabled("s1", "v1")).isTrue();
		assertThat(peerRules.enabledRules("s1")).hasSize(1);
	}
}
