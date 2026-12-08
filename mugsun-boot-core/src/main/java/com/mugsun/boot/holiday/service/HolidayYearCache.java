package com.mugsun.boot.holiday.service;

import com.alicp.jetcache.anno.CacheInvalidate;
import com.alicp.jetcache.anno.CacheType;
import com.alicp.jetcache.anno.Cached;
import com.mugsun.boot.holiday.entity.SysHoliday;
import com.mugsun.boot.holiday.mapper.SysHolidayMapper;
import com.mugsun.boot.tenant.TenantContext;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 按年份缓存节假日配置（JetCache BOTH + syncLocal 广播多实例同步）。
 * <p>以紧凑字符串格式缓存（避开分布式反序列化泛型擦除问题），并统一经 {@link TenantContext#ignore} 固定平台级缓存键。
 */
@Component
public class HolidayYearCache {

	public record DayRule(String dayType, String holidayName) {
	}

	private final SysHolidayMapper holidayMapper;
	private final ObjectProvider<HolidayYearCache> self;

	public HolidayYearCache(SysHolidayMapper holidayMapper, ObjectProvider<HolidayYearCache> self) {
		this.holidayMapper = holidayMapper;
		this.self = self;
	}

	/** 读取某年份的日期规则映射（date → rule） */
	public Map<LocalDate, DayRule> getYearRules(int year) {
		String raw = TenantContext.ignore(() -> self.getObject().loadEncodedYear(year));
		return decode(raw);
	}

	/** 清除某年份的两级缓存并广播其他实例失效 */
	public void evictYear(int year) {
		TenantContext.ignore(() -> {
			self.getObject().evictInternal(year);
			return null;
		});
	}

	@Cached(name = "holiday:year:", key = "#year", cacheType = CacheType.BOTH, syncLocal = true)
	public String loadEncodedYear(int year) {
		List<SysHoliday> rows = holidayMapper.selectListByQuery(
			QueryWrapper.create().eq("holiday_year", year).orderBy("holiday_date", true));
		if (rows.isEmpty()) {
			return "";
		}
		StringBuilder sb = new StringBuilder();
		for (SysHoliday row : rows) {
			if (row.getHolidayDate() == null || row.getDayType() == null) {
				continue;
			}
			if (!sb.isEmpty()) {
				sb.append('\n');
			}
			String safeName = row.getHolidayName() == null ? "" : row.getHolidayName().replace('\n', ' ').replace('\t', ' ');
			sb.append(row.getHolidayDate()).append('\t').append(row.getDayType()).append('\t').append(safeName);
		}
		return sb.toString();
	}

	@CacheInvalidate(name = "holiday:year:", key = "#year")
	public void evictInternal(int year) {
	}

	private static Map<LocalDate, DayRule> decode(String raw) {
		if (raw == null || raw.isEmpty()) {
			return Map.of();
		}
		Map<LocalDate, DayRule> map = new LinkedHashMap<>();
		for (String line : raw.split("\n")) {
			if (line.isEmpty()) {
				continue;
			}
			String[] parts = line.split("\t", 3);
			if (parts.length < 2) {
				continue;
			}
			LocalDate date = LocalDate.parse(parts[0]);
			String type = parts[1];
			String name = parts.length >= 3 ? parts[2] : "";
			map.put(date, new DayRule(type, name));
		}
		return map;
	}
}
