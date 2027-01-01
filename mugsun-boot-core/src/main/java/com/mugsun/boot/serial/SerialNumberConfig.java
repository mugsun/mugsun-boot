package com.mugsun.boot.serial;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Optional;

@Component
public class SerialNumberConfig {
	private final Clock clock;
	private final int segmentSize;

	public SerialNumberConfig(Optional<Clock> clock,
			@Value("${mugsun.serial-number.zone:Asia/Shanghai}") String zone,
			@Value("${mugsun.serial-number.segment-size:1000}") int segmentSize) {
		this.clock = clock.orElseGet(Clock::systemDefaultZone).withZone(ZoneId.of(zone));
		this.segmentSize = Math.max(1, segmentSize);
	}

	public ZonedDateTime now() {
		return ZonedDateTime.now(clock);
	}

	public int segmentSize() {
		return segmentSize;
	}
}
