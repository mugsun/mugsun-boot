package com.mugsun.boot.common.mask;

import com.mugsun.boot.common.sms.SmsGateway;

public final class ContactMask {
	private ContactMask() {
	}

	public static boolean phoneLike(String value) {
		String normalized = SmsGateway.normalizePhone(value);
		return normalized != null && normalized.matches("\\+?\\d{7,15}");
	}

	public static String phone(String value) {
		String normalized = SmsGateway.normalizePhone(value);
		if (normalized == null) {
			return null;
		}
		return normalized.matches("\\d{11}")
			? normalized.substring(0, 3) + "****" + normalized.substring(7) : "***";
	}

	public static String email(String value) {
		if (value == null) {
			return null;
		}
		int at = value.indexOf('@');
		if (at < 1 || at == value.length() - 1 || at != value.lastIndexOf('@')) {
			return "***";
		}
		return (at == 1 ? "" : value.substring(0, 1)) + "***" + value.substring(at);
	}
}
