package com.mugsun.boot.holiday.service;

import com.mugsun.boot.holiday.HolidayConstants;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 内置法定节假日与调休补班预置清单（支持按年份一键导入，已手工维护的日期不覆盖）。
 */
public final class HolidayBuiltinPresets {

	public record PresetEntry(LocalDate date, String name, String dayType) {
	}

	private static final Map<Integer, List<PresetEntry>> PRESETS = new LinkedHashMap<>();

	static {
		PRESETS.put(2025, build2025());
		PRESETS.put(2026, build2026());
	}

	private HolidayBuiltinPresets() {
	}

	public static List<Integer> supportedYears() {
		return List.copyOf(PRESETS.keySet());
	}

	public static List<PresetEntry> entriesForYear(int year) {
		return PRESETS.getOrDefault(year, List.of());
	}

	/** 2025 年国务院办公厅节假日安排 */
	private static List<PresetEntry> build2025() {
		List<PresetEntry> list = new ArrayList<>();
		// 元旦
		addRange(list, "2025-01-01", "2025-01-01", "元旦", HolidayConstants.TYPE_HOLIDAY);
		// 春节（除夕至初七）+ 调休补班
		addSingle(list, "2025-01-26", "春节调休补班", HolidayConstants.TYPE_WORKDAY);
		addRange(list, "2025-01-28", "2025-02-04", "春节", HolidayConstants.TYPE_HOLIDAY);
		addSingle(list, "2025-02-08", "春节调休补班", HolidayConstants.TYPE_WORKDAY);
		// 清明节
		addRange(list, "2025-04-04", "2025-04-06", "清明节", HolidayConstants.TYPE_HOLIDAY);
		// 劳动节 + 调休补班
		addSingle(list, "2025-04-27", "劳动节调休补班", HolidayConstants.TYPE_WORKDAY);
		addRange(list, "2025-05-01", "2025-05-05", "劳动节", HolidayConstants.TYPE_HOLIDAY);
		// 端午节
		addRange(list, "2025-05-31", "2025-06-02", "端午节", HolidayConstants.TYPE_HOLIDAY);
		// 国庆节、中秋节 + 调休补班
		addSingle(list, "2025-09-28", "国庆节调休补班", HolidayConstants.TYPE_WORKDAY);
		addRange(list, "2025-10-01", "2025-10-08", "国庆节、中秋节", HolidayConstants.TYPE_HOLIDAY);
		addSingle(list, "2025-10-11", "国庆节调休补班", HolidayConstants.TYPE_WORKDAY);
		return List.copyOf(list);
	}

	/** 2026 年国务院办公厅节假日安排 */
	private static List<PresetEntry> build2026() {
		List<PresetEntry> list = new ArrayList<>();
		// 元旦（1 月 1 日至 3 日，1 月 4 日补班）
		addRange(list, "2026-01-01", "2026-01-03", "元旦", HolidayConstants.TYPE_HOLIDAY);
		addSingle(list, "2026-01-04", "元旦调休补班", HolidayConstants.TYPE_WORKDAY);
		// 春节（2 月 15 日至 23 日，2 月 14 日、28 日补班）
		addSingle(list, "2026-02-14", "春节调休补班", HolidayConstants.TYPE_WORKDAY);
		addRange(list, "2026-02-15", "2026-02-23", "春节", HolidayConstants.TYPE_HOLIDAY);
		addSingle(list, "2026-02-28", "春节调休补班", HolidayConstants.TYPE_WORKDAY);
		// 清明节（4 月 4 日至 6 日）
		addRange(list, "2026-04-04", "2026-04-06", "清明节", HolidayConstants.TYPE_HOLIDAY);
		// 劳动节（5 月 1 日至 5 日，5 月 9 日补班）
		addRange(list, "2026-05-01", "2026-05-05", "劳动节", HolidayConstants.TYPE_HOLIDAY);
		addSingle(list, "2026-05-09", "劳动节调休补班", HolidayConstants.TYPE_WORKDAY);
		// 端午节（6 月 19 日至 21 日）
		addRange(list, "2026-06-19", "2026-06-21", "端午节", HolidayConstants.TYPE_HOLIDAY);
		// 中秋节（9 月 25 日至 27 日）
		addRange(list, "2026-09-25", "2026-09-27", "中秋节", HolidayConstants.TYPE_HOLIDAY);
		// 国庆节（10 月 1 日至 7 日，9 月 20 日、10 月 10 日补班）
		addSingle(list, "2026-09-20", "国庆节调休补班", HolidayConstants.TYPE_WORKDAY);
		addRange(list, "2026-10-01", "2026-10-07", "国庆节", HolidayConstants.TYPE_HOLIDAY);
		addSingle(list, "2026-10-10", "国庆节调休补班", HolidayConstants.TYPE_WORKDAY);
		return List.copyOf(list);
	}

	private static void addRange(List<PresetEntry> list, String start, String end, String name, String type) {
		LocalDate d = LocalDate.parse(start);
		LocalDate last = LocalDate.parse(end);
		while (!d.isAfter(last)) {
			list.add(new PresetEntry(d, name, type));
			d = d.plusDays(1);
		}
	}

	private static void addSingle(List<PresetEntry> list, String date, String name, String type) {
		list.add(new PresetEntry(LocalDate.parse(date), name, type));
	}
}
