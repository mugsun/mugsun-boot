package com.mugsun.boot.track;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.mugsun.boot.cache.ReplicaInvalidations;
import com.mugsun.boot.cache.ReplicaInvalidations.Topic;
import com.mugsun.boot.common.constant.TrackConstants;
import org.springframework.beans.factory.annotation.Autowired;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.boot.track.entity.TrackApp;
import com.mugsun.boot.track.mapper.TrackAppMapper;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * 埋点接入应用查询：collect/config 公开端点的 appKey 校验与配置下发数据源。
 * <p>本地 Caffeine 缓存 {@value TrackConstants#APP_CACHE_TTL_MS}ms（含不存在的负缓存，
 * 防伪 app_key 高频打库）。提交后广播失效，重新订阅时清空本地缓存。
 * <p>track_app 带 tenant_id 列且 collect 无会话上下文，查询经 {@link TenantContext#ignore} 显式放行
 * （appKey 本身即检索键，租户隔离由服务端映射 tenant_id 保证）；{@link TrackDS} 注解路由埋点库。
 */
@Service
@TrackDS
public class TrackAppService {

	private final TrackAppMapper trackAppMapper;
	private final ReplicaInvalidations invalidations;
	private final Cache<String, Optional<TrackApp>> cache = Caffeine.newBuilder()
		.maximumSize(4_096).expireAfterWrite(TrackConstants.APP_CACHE_TTL_MS, TimeUnit.MILLISECONDS)
		.build();

	TrackAppService(TrackAppMapper trackAppMapper) {
		this(trackAppMapper, ReplicaInvalidations.local());
	}

	@Autowired
	public TrackAppService(TrackAppMapper trackAppMapper, ReplicaInvalidations invalidations) {
		this.trackAppMapper = trackAppMapper;
		this.invalidations = invalidations;
		invalidations.subscribe((topic, id) -> {
			if (topic == Topic.CATCH_UP) {
				cache.invalidateAll();
			} else if (topic == Topic.TRACK_APP) {
				cache.invalidate(id);
			}
		});
	}

	/** 按 appKey 查应用（缓存 30s；不存在返回 empty） */
	public Optional<TrackApp> findByAppKey(String appKey) {
		return cache.get(appKey, key -> Optional.ofNullable(TenantContext.ignore(() ->
			trackAppMapper.selectOneByQuery(QueryWrapper.create().eq("app_key", key)))));
	}

	/** 按 appKey 查可采集应用（存在且 enabled=1；否则 empty=拒收） */
	public Optional<TrackApp> findCollectable(String appKey) {
		return findByAppKey(appKey).filter(app -> app.getEnabled() != null && app.getEnabled() == 1);
	}

	/** 失效指定 appKey 的各副本缓存（管理端变更/删除后调用，采集端即时感知，不等 TTL） */
	public void evict(String appKey) {
		invalidations.publish(Topic.TRACK_APP, appKey);
	}
}
