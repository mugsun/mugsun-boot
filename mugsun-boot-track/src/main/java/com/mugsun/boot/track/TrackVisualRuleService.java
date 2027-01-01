package com.mugsun.boot.track;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.mugsun.boot.cache.ReplicaInvalidations;
import com.mugsun.boot.cache.ReplicaInvalidations.Topic;
import com.mugsun.boot.common.constant.TrackConstants;
import org.springframework.beans.factory.annotation.Autowired;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.boot.track.entity.TrackVisualRule;
import com.mugsun.boot.track.mapper.TrackVisualRuleMapper;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 圈选规则配置下发（G104）：/track/config 的 visualRules 数据源。
 * <p>本地 Caffeine 缓存 {@value TrackConstants#APP_CACHE_TTL_MS}ms（含空规则负缓存，
 * 防无规则应用高频打库），键 appKey。提交后广播失效，重新订阅时清空本地缓存。
 * <p>track_visual_rule 带 tenant_id 列且 config 无会话上下文，查询经 {@link TenantContext#ignore} 显式放行
 * （appKey 本身即检索键即边界——app_key 全局唯一，规则归属由写入端裁定 tenant_id 保证，同
 * {@link TrackAppService} 口径）；{@link TrackDS} 注解路由埋点库。
 */
@Service
@TrackDS
public class TrackVisualRuleService {

	private final TrackVisualRuleMapper visualRuleMapper;
	private final ReplicaInvalidations invalidations;
	private final Cache<String, List<Map<String, Object>>> cache = Caffeine.newBuilder()
		.maximumSize(1_024).expireAfterWrite(TrackConstants.APP_CACHE_TTL_MS, TimeUnit.MILLISECONDS)
		.build();

	TrackVisualRuleService(TrackVisualRuleMapper visualRuleMapper) {
		this(visualRuleMapper, ReplicaInvalidations.local());
	}

	@Autowired
	public TrackVisualRuleService(TrackVisualRuleMapper visualRuleMapper, ReplicaInvalidations invalidations) {
		this.visualRuleMapper = visualRuleMapper;
		this.invalidations = invalidations;
		invalidations.subscribe((topic, id) -> {
			if (topic == Topic.CATCH_UP) {
				cache.invalidateAll();
			} else if (topic == Topic.TRACK_VISUAL_RULE) {
				cache.invalidate(id);
			}
		});
	}

	/**
	 * 应用启用圈选规则投影（缓存 30s）：status=1 按 update_time 倒序，限
	 * {@value TrackConstants#VISUAL_RULES_MAX} 条；投影 [{event, selector, routePath, matchText}]
	 * （null 直出，SDK 端归一）。
	 */
	public List<Map<String, Object>> enabledRules(String appKey) {
		return cache.get(appKey, this::loadRules);
	}

	private List<Map<String, Object>> loadRules(String appKey) {
		List<TrackVisualRule> rows = TenantContext.ignore(() -> visualRuleMapper.selectListByQuery(
			QueryWrapper.create()
				.where("app_key = ?", appKey)
				.and("status = 1")
				.orderBy("update_time", false)
				.limit(TrackConstants.VISUAL_RULES_MAX)));
		List<Map<String, Object>> rules = new ArrayList<>(rows.size());
		for (TrackVisualRule row : rows) {
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("event", row.getEventName());
			item.put("selector", row.getSelector());
			item.put("routePath", row.getRoutePath());
			item.put("matchText", row.getMatchText());
			rules.add(item);
		}
		return List.copyOf(rules);
	}

	/** 失效指定 appKey 的规则缓存（管理端确认/编辑/删除后调用，config 端即时感知，不等 TTL） */
	public void evict(String appKey) {
		invalidations.publish(Topic.TRACK_VISUAL_RULE, appKey);
	}
}
