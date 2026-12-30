package com.mugsun.boot.holiday.service;

import com.mugsun.boot.common.tx.AfterCommit;
import com.mugsun.boot.common.web.PageBounds;
import com.mugsun.boot.gen.DbDialects;
import com.mugsun.boot.gen.RuntimeSql;

import com.mugsun.boot.holiday.HolidayConstants;
import com.mugsun.boot.holiday.dto.HolidayDayVO;
import com.mugsun.boot.holiday.dto.WorkdayRangeVO;
import com.mugsun.boot.holiday.entity.SysHoliday;
import com.mugsun.boot.holiday.mapper.SysHolidayMapper;
import com.mugsun.boot.tenant.TenantContext;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 节假日与工作日计算服务：
 * <ul>
 *   <li>供流程 SLA、定时任务跳过节假日、考勤计费等业务模块直接注入调用；</li>
 *   <li>数据库显式配置（节假日 / 调休补班）优先于默认周末规则；</li>
 *   <li>按年份走 JetCache 两级缓存并广播多实例失效。</li>
 * </ul>
 */
@Service
public class HolidayService {

	private static final int MAX_RANGE_DAYS = 3660;
	private static final int MAX_OFFSET_WORKDAYS = 1000;

	private final SysHolidayMapper holidayMapper;
	private final HolidayYearCache yearCache;
	private final JdbcTemplate jdbc;

	public HolidayService(SysHolidayMapper holidayMapper, HolidayYearCache yearCache, DataSource dataSource) {
		this.holidayMapper = holidayMapper;
		this.yearCache = yearCache;
		this.jdbc = new JdbcTemplate(dataSource);
	}

	public Page<SysHoliday> page(long pageNum, long pageSize, Integer year, String dayType, String name) {
		QueryWrapper q = QueryWrapper.create().orderBy("holiday_date", true);
		if (year != null) {
			q.eq("holiday_year", year);
		}
		if (dayType != null && !dayType.isBlank()) {
			q.eq("day_type", dayType.trim().toUpperCase(Locale.ROOT));
		}
		if (name != null && !name.isBlank()) {
			q.like("holiday_name", PageBounds.escapeLike(name.trim()));
		}
		return TenantContext.ignore(() -> holidayMapper.paginate(PageBounds.num(pageNum), PageBounds.size(pageSize), q));
	}

	@Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
	public void submit(SysHoliday input) {
		if (input == null || input.getHolidayDate() == null) {
			throw new ServiceException("请选择具体日期后再保存");
		}
		LocalDate date = input.getHolidayDate();
		String name = requireText(input.getHolidayName(), "请填写节假日或补班名称", "名称请控制在 64 字以内", 64);
		String type = normalizeType(input.getDayType());
		String remark = input.getRemark() == null ? null : input.getRemark().trim();
		if (remark != null && remark.length() > 255) {
			throw new ServiceException("备注请控制在 255 字以内");
		}

		SysHoliday sameDate = TenantContext.ignore(() ->
			holidayMapper.selectOneByQuery(QueryWrapper.create().eq("holiday_date", date)));
		Set<Integer> affectedYears = new HashSet<>();
		affectedYears.add(date.getYear());
		if (input.getId() == null) {
			if (sameDate != null) {
				throw new ServiceException("该日期已配置节假日规则。请直接编辑原记录");
			}
			SysHoliday row = new SysHoliday();
			row.setHolidayDate(date);
			row.setHolidayYear(date.getYear());
			row.setHolidayName(name);
			row.setDayType(type);
			row.setRemark(remark);
			row.sanitizeForInsert();
			TenantContext.ignore(() -> holidayMapper.insertSelective(row));
		} else {
			if (sameDate != null && !input.getId().equals(sameDate.getId())) {
				throw new ServiceException("该日期已配置节假日规则。请直接编辑原记录");
			}
			SysHoliday exist = lockHoliday(input.getId());
			if (exist == null) {
				throw new ServiceException("节假日配置不存在，或已被删除，请刷新列表后重试");
			}
			Integer oldYear = exist.getHolidayYear();
			exist.setHolidayDate(date);
			exist.setHolidayYear(date.getYear());
			exist.setHolidayName(name);
			exist.setDayType(type);
			exist.setRemark(remark);
			exist.sanitizeForUpdate();
			TenantContext.ignore(() -> holidayMapper.update(exist));
			if (oldYear != null) {
				affectedYears.add(oldYear);
			}
		}
		evictAfterCommit(affectedYears);
	}

	@Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
	public void remove(List<Long> ids) {
		if (ids == null || ids.isEmpty()) {
			throw new ServiceException("请从列表里选择要删除的节假日配置");
		}
		PageBounds.requireBatchLimit(ids);
		Set<Integer> affectedYears = new HashSet<>();
		int removed = 0;
		// 批量删除按主键升序逐行加锁，避免交叉批次以相反顺序等待。
		for (Long id : ids.stream().filter(java.util.Objects::nonNull).distinct().sorted().toList()) {
			SysHoliday exist = lockHoliday(id);
			if (exist != null) {
				TenantContext.ignore(() -> holidayMapper.deleteById(id));
				if (exist.getHolidayYear() != null) {
					affectedYears.add(exist.getHolidayYear());
				}
				removed++;
			}
		}
		if (removed == 0) {
			throw new ServiceException("所选节假日配置不存在或已被删除，请刷新列表后重试");
		}
		evictAfterCommit(affectedYears);
	}

	/** 按内置法定安排幂等初始化指定年份（已有日期不覆盖），返回新增条数 */
	@Transactional(rollbackFor = Exception.class)
	public int initYear(int year) {
		List<HolidayBuiltinPresets.PresetEntry> presets = HolidayBuiltinPresets.entriesForYear(year);
		if (presets.isEmpty()) {
			throw new ServiceException("暂未内置该年份的法定节假日数据，请手工添加或选择已支持的年份");
		}
		List<SysHoliday> existing = TenantContext.ignore(() ->
			holidayMapper.selectListByQuery(QueryWrapper.create().eq("holiday_year", year)));
		Set<LocalDate> existingDates = new HashSet<>();
		for (SysHoliday row : existing) {
			if (row.getHolidayDate() != null) {
				existingDates.add(row.getHolidayDate());
			}
		}
		int inserted = 0;
		for (HolidayBuiltinPresets.PresetEntry entry : presets) {
			if (existingDates.contains(entry.date())) {
				continue;
			}
			SysHoliday row = new SysHoliday();
			row.setHolidayDate(entry.date());
			row.setHolidayYear(year);
			row.setHolidayName(entry.name());
			row.setDayType(entry.dayType());
			row.setRemark("内置法定节假日");
			row.sanitizeForInsert();
			TenantContext.ignore(() -> holidayMapper.insertSelective(row));
			inserted++;
		}
		if (inserted > 0) {
			evictAfterCommit(Set.of(year));
		}
		return inserted;
	}

	// 跨六方言行锁直读最新已提交行（SQL Server 走 WITH (UPDLOCK, ROWLOCK)），等待并发写入提交后再取当前年份。
	private SysHoliday lockHoliday(Long id) {
		if (id == null) {
			return null;
		}
		List<SysHoliday> rows = jdbc.query(
			RuntimeSql.lockRow(DbDialects.current(), "sys_holiday",
				"id, holiday_year, holiday_date, holiday_name, day_type, remark",
				"id = ? AND is_deleted = 0"),
			(rs, n) -> {
				SysHoliday row = new SysHoliday();
				row.setId(rs.getLong("id"));
				Object yearObj = rs.getObject("holiday_year");
				row.setHolidayYear(yearObj == null ? null : ((Number) yearObj).intValue());
				java.sql.Date date = rs.getDate("holiday_date");
				row.setHolidayDate(date == null ? null : date.toLocalDate());
				row.setHolidayName(rs.getString("holiday_name"));
				row.setDayType(rs.getString("day_type"));
				row.setRemark(rs.getString("remark"));
				return row;
			}, id);
		return rows.isEmpty() ? null : rows.get(0);
	}

	private void evictAfterCommit(Set<Integer> years) {
		Set<Integer> snapshot = Set.copyOf(years);
		AfterCommit.execute(() -> snapshot.forEach(yearCache::evictYear));
	}

	/** 查询单日状态 */
	public HolidayDayVO check(LocalDate date) {
		if (date == null) {
			throw new ServiceException("请指定要查询的日期");
		}
		return resolveDay(date, yearCache.getYearRules(date.getYear()));
	}

	/** 判断指定日期是否为工作日（含调休补班） */
	public boolean isWorkday(LocalDate date) {
		return check(date).workday();
	}

	/** 判断指定日期是否为节假日或周末休息日 */
	public boolean isHoliday(LocalDate date) {
		return !isWorkday(date);
	}

	/** 按月或按年返回逐日日历状态 */
	public List<HolidayDayVO> calendar(int year, Integer month) {
		if (year < 1970 || year > 2100) {
			throw new ServiceException("年份须在 1970 到 2100 之间");
		}
		if (month != null && (month < 1 || month > 12)) {
			throw new ServiceException("月份须在 1 到 12 之间");
		}
		Map<LocalDate, HolidayYearCache.DayRule> rules = yearCache.getYearRules(year);
		LocalDate start = month == null ? LocalDate.of(year, 1, 1) : LocalDate.of(year, month, 1);
		LocalDate end = month == null ? LocalDate.of(year, 12, 31) : YearMonth.of(year, month).atEndOfMonth();
		List<HolidayDayVO> days = new ArrayList<>();
		for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
			days.add(resolveDay(d, rules));
		}
		return days;
	}

	/** 统计日期区间内（含起止日）的工作日、休息日与法定节假日天数 */
	public WorkdayRangeVO countWorkdays(LocalDate start, LocalDate end) {
		if (start == null || end == null) {
			throw new ServiceException("请填写开始日期和结束日期");
		}
		if (start.isAfter(end)) {
			throw new ServiceException("开始日期不能晚于结束日期");
		}
		long total = ChronoUnit.DAYS.between(start, end) + 1;
		if (total > MAX_RANGE_DAYS) {
			throw new ServiceException("单次统计跨度不能超过 10 年");
		}
		Map<Integer, Map<LocalDate, HolidayYearCache.DayRule>> yearMaps = new HashMap<>();
		long workdays = 0;
		long holidays = 0;
		for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
			Map<LocalDate, HolidayYearCache.DayRule> rules = yearMaps.computeIfAbsent(d.getYear(), yearCache::getYearRules);
			HolidayDayVO info = resolveDay(d, rules);
			if (info.workday()) {
				workdays++;
			} else if (HolidayConstants.STATUS_HOLIDAY.equals(info.dayType())) {
				holidays++;
			}
		}
		return new WorkdayRangeVO(start, end, total, workdays, total - workdays, holidays);
	}

	/** 计算基准日期顺延或提前 N 个工作日后的目标日期（offset=0 若当天非工作日则顺延到下一工作日） */
	public LocalDate addWorkdays(LocalDate start, int offset) {
		if (start == null) {
			throw new ServiceException("请填写基准日期");
		}
		if (Math.abs(offset) > MAX_OFFSET_WORKDAYS) {
			throw new ServiceException("顺延工作日偏移量须在 -1000 到 1000 之间");
		}
		Map<Integer, Map<LocalDate, HolidayYearCache.DayRule>> yearMaps = new HashMap<>();
		LocalDate cursor = start;
		if (offset == 0) {
			while (!resolveDay(cursor, yearMaps.computeIfAbsent(cursor.getYear(), yearCache::getYearRules)).workday()) {
				cursor = cursor.plusDays(1);
			}
			return cursor;
		}
		int step = offset > 0 ? 1 : -1;
		int remaining = Math.abs(offset);
		while (remaining > 0) {
			cursor = cursor.plusDays(step);
			Map<LocalDate, HolidayYearCache.DayRule> rules = yearMaps.computeIfAbsent(cursor.getYear(), yearCache::getYearRules);
			if (resolveDay(cursor, rules).workday()) {
				remaining--;
			}
		}
		return cursor;
	}

	private static HolidayDayVO resolveDay(LocalDate date, Map<LocalDate, HolidayYearCache.DayRule> rules) {
		DayOfWeek dow = date.getDayOfWeek();
		int dayOfWeek = dow.getValue();
		HolidayYearCache.DayRule rule = rules.get(date);
		if (rule != null) {
			if (HolidayConstants.TYPE_HOLIDAY.equals(rule.dayType())) {
				return new HolidayDayVO(date, dayOfWeek, HolidayConstants.STATUS_HOLIDAY, false, rule.holidayName(), true);
			}
			if (HolidayConstants.TYPE_WORKDAY.equals(rule.dayType())) {
				return new HolidayDayVO(date, dayOfWeek, HolidayConstants.STATUS_ADJUSTED_WORKDAY, true, rule.holidayName(), true);
			}
		}
		boolean weekend = dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY;
		return new HolidayDayVO(
			date,
			dayOfWeek,
			weekend ? HolidayConstants.STATUS_WEEKEND : HolidayConstants.STATUS_WORKDAY,
			!weekend,
			null,
			false
		);
	}

	private static String requireText(String raw, String empty, String tooLong, int max) {
		if (raw == null || raw.isBlank()) {
			throw new ServiceException(empty);
		}
		String text = raw.trim();
		if (text.length() > max) {
			throw new ServiceException(tooLong);
		}
		return text;
	}

	private static String normalizeType(String raw) {
		if (raw == null || raw.isBlank()) {
			throw new ServiceException("请选择节假日或调休补班类型");
		}
		String type = raw.trim().toUpperCase(Locale.ROOT);
		if (!HolidayConstants.VALID_CONFIG_TYPES.contains(type)) {
			throw new ServiceException("日期类型只支持 HOLIDAY 或 WORKDAY");
		}
		return type;
	}
}
