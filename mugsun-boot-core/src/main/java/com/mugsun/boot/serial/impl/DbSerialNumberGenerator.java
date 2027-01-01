package com.mugsun.boot.serial.impl;

import com.mugsun.boot.serial.AbstractSerialNumberGenerator;
import com.mugsun.boot.serial.SerialNumberConfig;
import com.mugsun.boot.serial.SerialNumberInfo;
import com.mugsun.boot.serial.SerialSegmentAllocator;
import org.springframework.stereotype.Component;

import java.time.ZonedDateTime;

/** DB 策略仅保留本批所需的号码，与缓冲策略共享持久化高水位。 */
@Component
public class DbSerialNumberGenerator extends AbstractSerialNumberGenerator {

	public DbSerialNumberGenerator(SerialSegmentAllocator allocator, SerialNumberConfig config) {
		super(allocator, config);
	}

	@Override
	protected long take(SerialNumberInfo info, ZonedDateTime now, int size) {
		return allocator.reserve(info, now, size).startExclusive();
	}

	@Override
	public String type() {
		return "db";
	}
}
