package com.mugsun.boot.security;

import java.util.Locale;
import java.util.Set;

public final class HttpMethodClassifier {
	public static final Set<String> READ_METHODS = Set.of("GET", "HEAD", "OPTIONS");

	private HttpMethodClassifier() {
	}

	public static boolean isReadMethod(String method) {
		return method != null && READ_METHODS.contains(method.toUpperCase(Locale.ROOT));
	}
}
