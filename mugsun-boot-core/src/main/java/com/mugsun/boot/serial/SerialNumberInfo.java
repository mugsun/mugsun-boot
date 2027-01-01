package com.mugsun.boot.serial;

import com.mugsun.boot.serial.entity.SysSerialNumber;
import com.mugsun.core.tool.exception.ServiceException;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 规则解析结果：由 format 一次解析出周期标志与数字占位，供生成时复用
 */
public record SerialNumberInfo(String code, SerialRuleType ruleType, long initNumber, String format,
							   int stepRandomRange, int numberCount, String numberFormat,
							   boolean haveYear, boolean haveMonth, boolean haveDay) {

	private static final Pattern DIGITS = Pattern.compile("\\[n+\\]");
	private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("uuuuMM", Locale.ROOT);

	public String periodKey(LocalDate date) {
		return switch (ruleType) {
			case NONE -> "all";
			case YEAR -> String.valueOf(date.getYear());
			case MONTH -> date.format(MONTH);
			case DAY -> date.format(DateTimeFormatter.BASIC_ISO_DATE);
		};
	}

	public static SerialNumberInfo parse(SysSerialNumber e) {
		if (e == null) {
			throw new ServiceException("请填写单号编码");
		}
		SerialRuleType type = SerialRuleType.parse(e.getRuleType());
		if (type == null) {
			throw new ServiceException("周期请选择不重置、按年、按月或按日");
		}
		String format = e.getFormat() == null ? "" : e.getFormat();
		if (format.isBlank()) {
			throw new ServiceException("请填写单号格式。数字位写成 [nnnnn]，日期可以写成 [yyyy][mm][dd]");
		}
		var digits = DIGITS.matcher(format);
		if (!digits.find()) {
			throw new ServiceException("格式里要有数字占位，例如 [nnnnn]。请补上后再保存");
		}
		Integer range = e.getStepRandomRange();
		if (range == null || range < 1 || range > 100) {
			throw new ServiceException("步长随机上限请填写 1 到 100 的整数。填 1 表示每次加 1");
		}
		boolean year = format.contains("[yyyy]") || format.contains("[yy]");
		boolean month = format.contains("[mm]") || format.contains("[MM]");
		boolean day = format.contains("[dd]");
		if (type == SerialRuleType.DAY && !(year && month && day)) {
			throw new ServiceException("按日重置时，格式里要包含年份（[yyyy]或[yy]）、月份[mm]和日期[dd]");
		}
		if (type == SerialRuleType.MONTH && !(year && month)) {
			throw new ServiceException("按月重置时，格式里要包含年份（[yyyy]或[yy]）和月份[mm]");
		}
		if (type == SerialRuleType.YEAR && !year) {
			throw new ServiceException("按年重置时，格式里要包含年份（[yyyy]或[yy]）");
		}
		return new SerialNumberInfo(e.getCode(), type, e.getInitNumber() == null ? 0L : e.getInitNumber(),
			format, range, digits.group().length() - 2, Pattern.quote(digits.group()), year, month, day);
	}
}
