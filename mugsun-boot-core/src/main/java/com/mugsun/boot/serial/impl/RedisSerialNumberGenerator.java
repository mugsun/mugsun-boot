package com.mugsun.boot.serial.impl;

import com.mugsun.boot.serial.AbstractSerialNumberGenerator;
import com.mugsun.boot.serial.SerialNumberConfig;
import com.mugsun.boot.serial.SerialNumberInfo;
import com.mugsun.boot.serial.SerialSegmentAllocator;
import org.springframework.stereotype.Component;

import java.time.ZonedDateTime;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;
import java.util.concurrent.locks.ReentrantLock;

/** 保留 redis 策略名。每个副本独占已提交号段，由本地游标发号，Redis 回退或清空不影响游标。 */
@Component
public class RedisSerialNumberGenerator extends AbstractSerialNumberGenerator {

	private record Key(String code, String period) {
	}

	private static final class Cursor {
		final ReentrantLock lock = new ReentrantLock();
		long current;
		long end;
	}

	private final Cache<Key, Cursor> buffers = Caffeine.newBuilder()
		.maximumSize(4096).expireAfterAccess(Duration.ofHours(2)).build();

	public RedisSerialNumberGenerator(SerialSegmentAllocator allocator, SerialNumberConfig config) {
		super(allocator, config);
	}

	@Override
	protected long take(SerialNumberInfo info, ZonedDateTime now, int size) {
		var key = new Key(info.code(), info.periodKey(now.toLocalDate()));
		Cursor cursor = buffers.get(key, ignored -> new Cursor());
		cursor.lock.lock();
		try {
			if (cursor.end - cursor.current < size) {
				var next = allocator.reserve(info, now, Math.max(size, config.segmentSize()));
				cursor.current = next.startExclusive();
				cursor.end = next.endInclusive();
			}
			long start = cursor.current;
			cursor.current = Math.addExact(start, size);
			return start;
		} finally {
			cursor.lock.unlock();
		}
	}

	@Override
	public String type() {
		return "redis";
	}
}
