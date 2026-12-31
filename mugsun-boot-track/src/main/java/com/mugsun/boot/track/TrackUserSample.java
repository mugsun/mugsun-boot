package com.mugsun.boot.track;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 取样前统计人数。留存查询没有命中时仍有一行 cohortSize，此时设备列为空。 */
final class TrackUserSample {
	private TrackUserSample() {
	}

	static Map<String, Object> page(Map<String, Object> result, int limit, List<Map<String, Object>> rows) {
		long total = rows.isEmpty() ? 0 : ((Number) rows.getFirst().get("total")).longValue();
		List<Map<String, Object>> items = new ArrayList<>();
		for (var row : rows) {
			if (row.get("distinctId") != null) {
				var item = new LinkedHashMap<>(row);
				item.remove("total");
				item.remove("cohortSize");
				items.add(item);
			}
		}
		result.put("totalMatched", total);
		result.put("limit", limit);
		result.put("truncated", total > items.size());
		result.put("items", items);
		return result;
	}
}
