package com.mugsun.boot.track;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.mugsun.boot.cache.ReplicaInvalidations;
import com.mugsun.boot.cache.ReplicaInvalidations.Topic;
import com.mugsun.boot.common.constant.TrackConstants;
import org.springframework.beans.factory.annotation.Autowired;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.boot.track.entity.TrackEventDef;
import com.mugsun.boot.track.mapper.TrackEventDefMapper;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;

/**
 * 事件定义停用判定（G105，§4.5 语义兑现）：collect 摄入链路的事件级拒收数据源。
 * <p>语义：track_event_def 无定义/已删 = 未停用（自动注册语义默认启用）；status=0 = 停用拒收。
 * <p>本地 Caffeine 缓存 {@value TrackConstants#EVENT_DEF_CACHE_TTL_MS}ms（含「未停用」负缓存，
 * 防高热事件名高频打库），键 {@code appKey + '\0' + eventName}。提交后广播失效，重新订阅时清空本地缓存。
 * <p>track_event_def 带 tenant_id 列且 collect 无会话上下文，查询经 {@link TenantContext#ignore} 显式放行
 * （appKey+eventName 本身即检索键，租户隔离由写入端裁定 tenant_id 保证）；{@link TrackDS} 注解路由埋点库。
 */
@Service
@TrackDS
public class TrackEventDefService {

	private final TrackEventDefMapper trackEventDefMapper;
	private final ReplicaInvalidations invalidations;
	private final Cache<String, Boolean> cache = Caffeine.newBuilder()
		.maximumSize(16_384).expireAfterWrite(TrackConstants.EVENT_DEF_CACHE_TTL_MS, TimeUnit.MILLISECONDS)
		.build();

	TrackEventDefService(TrackEventDefMapper trackEventDefMapper) {
		this(trackEventDefMapper, ReplicaInvalidations.local());
	}

	@Autowired
	public TrackEventDefService(TrackEventDefMapper trackEventDefMapper, ReplicaInvalidations invalidations) {
		this.trackEventDefMapper = trackEventDefMapper;
		this.invalidations = invalidations;
		invalidations.subscribe((topic, id) -> {
			if (topic == Topic.CATCH_UP) {
				cache.invalidateAll();
			} else if (topic == Topic.TRACK_EVENT_DEF) {
				cache.invalidate(id);
			}
		});
	}

	/** 事件是否已停用（缓存 30s；无定义/已删/状态启用 = false，status=0 = true） */
	public boolean isDisabled(String appKey, String eventName) {
		String key = appKey + '\0' + eventName;
		return cache.get(key, ignored -> {
			TrackEventDef def = TenantContext.ignore(() -> trackEventDefMapper.selectOneByQuery(
				QueryWrapper.create().eq("app_key", appKey).eq("event_name", eventName)));
			return def != null && def.getStatus() != null && def.getStatus() == 0;
		});
	}

	/** 失效指定事件定义的各副本缓存（管理端变更后调用，采集端即时感知，不等 TTL） */
	public void evict(String appKey, String eventName) {
		invalidations.publish(Topic.TRACK_EVENT_DEF, appKey + '\0' + eventName);
	}
}
