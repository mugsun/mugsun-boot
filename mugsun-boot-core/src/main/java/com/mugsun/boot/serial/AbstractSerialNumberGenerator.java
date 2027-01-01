package com.mugsun.boot.serial;

import cn.hutool.core.util.IdUtil;
import com.mugsun.boot.gen.DbDialects;
import com.mugsun.boot.gen.RuntimeSql;
import com.mugsun.boot.gen.SqlDialect;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.row.Db;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

public abstract class AbstractSerialNumberGenerator implements SerialNumberGenerator {
	private static final Logger log = LoggerFactory.getLogger(AbstractSerialNumberGenerator.class);
	protected final SerialSegmentAllocator allocator;
	protected final SerialNumberConfig config;

	protected AbstractSerialNumberGenerator(SerialSegmentAllocator allocator, SerialNumberConfig config) {
		this.allocator = allocator;
		this.config = config;
	}

	@Override
	public List<String> generate(SerialNumberInfo info, int count) {
		ZonedDateTime now = config.now();
		try {
			int[] steps = new int[count];
			int size = 0;
			for (int i = 0; i < count; i++) {
				steps[i] = ThreadLocalRandom.current().nextInt(1, info.stepRandomRange() + 1);
				size = Math.addExact(size, steps[i]);
			}
			long number = take(info, now, size);
			List<Long> numbers = new ArrayList<>(count);
			for (int step : steps) {
				number = Math.addExact(number, step);
				numbers.add(number);
			}
			var result = new GenerateResult(info.code(), number, now.toLocalDateTime().truncatedTo(ChronoUnit.SECONDS), numbers);
			persist(result, info.ruleType());
			return format(result, info);
		} catch (ServiceException ex) {
			throw ex;
		} catch (RuntimeException ex) {
			log.warn("单号生成失败 {}", ex.getClass().getSimpleName());
			throw new ServiceException("单号生成失败，请稍后重试");
		}
	}

	protected abstract long take(SerialNumberInfo info, ZonedDateTime now, int size);

	/** 替换 [yyyy][mm][dd] 周期占位与前补零的 [n..n] 数字占位 */
	protected List<String> format(GenerateResult result, SerialNumberInfo info) {
		LocalDate date = result.lastTime().toLocalDate();
		String base = info.format();
		if (info.haveYear()) {
			base = base.replace("[yyyy]", pad(date.getYear(), 4)).replace("[yy]", pad(date.getYear() % 100, 2));
		}
		if (info.haveMonth()) {
			String month = pad(date.getMonthValue(), 2);
			base = base.replace("[mm]", month).replace("[MM]", month);
		}
		if (info.haveDay()) {
			base = base.replaceAll(SerialRuleType.DAY.getRegex(), pad(date.getDayOfMonth(), 2));
		}
		List<String> list = new ArrayList<>(result.numberList().size());
		for (Long number : result.numberList()) {
			list.add(base.replaceAll(info.numberFormat(), padNumber(number, info.numberCount())));
		}
		return list;
	}

	private String pad(int value, int width) {
		return String.format(Locale.ROOT, "%0" + width + "d", value);
	}

	private String padNumber(long number, int width) {
		String s = String.valueOf(number);
		return s.length() >= width ? s : "0".repeat(width - s.length()) + s;
	}

	/** 展示末值和每日统计独立于号段高水位。 */
	protected void persist(GenerateResult result, SerialRuleType type) {
		LocalDate today = result.lastTime().toLocalDate();
		LocalDate start = switch (type) {
			case YEAR -> today.withDayOfYear(1);
			case MONTH -> today.withDayOfMonth(1);
			case DAY -> today;
			case NONE -> LocalDate.of(1000, 1, 1);
		};
		LocalDate next = switch (type) {
			case YEAR -> start.plusYears(1);
			case MONTH -> start.plusMonths(1);
			case DAY -> start.plusDays(1);
			case NONE -> LocalDate.of(9999, 12, 31);
		};
		Db.updateBySql(RuntimeSql.updateSerialLast(), start.atStartOfDay(), result.lastNumber(),
			result.lastNumber(), result.lastTime(), result.lastTime(), result.code(), next.atStartOfDay());
		SqlDialect d = DbDialects.current();
		Db.updateBySql(RuntimeSql.upsertSerialRecord(d), IdUtil.getSnowflakeNextId(), result.code(),
			today, result.lastNumber(), result.lastTime(), (long) result.numberList().size());
	}
}
