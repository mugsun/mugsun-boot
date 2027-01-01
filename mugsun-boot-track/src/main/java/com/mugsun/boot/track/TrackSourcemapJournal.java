package com.mugsun.boot.track;

import cn.hutool.core.util.IdUtil;
import com.mugsun.boot.common.constant.TrackConstants;
import com.mugsun.boot.track.entity.TrackSourcemap;
import com.mugsun.boot.track.job.TrackJobGuard;
import com.mugsun.core.tool.exception.ServiceException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

/** 0 为未发布上传，1 为只允许回收。事务内只移动登记，事务外才操作存储。 */
@Component
@TrackDS
public class TrackSourcemapJournal {
	private static final Logger log = LoggerFactory.getLogger(TrackSourcemapJournal.class);
	private final JdbcTemplate jdbc;
	private final TransactionTemplate tx;
	private final TrackSourcemapStorage storage;
	private final TrackJobGuard jobs;

	public TrackSourcemapJournal(DataSource dataSource, TrackSourcemapStorage storage, TrackJobGuard jobs) {
		this.jdbc = new JdbcTemplate(dataSource);
		this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
		this.storage = storage;
		this.jobs = jobs;
	}

	record Pending(long id, TrackSourcemap row) {}
	private record Outcome(boolean published, Long cleanupId) {}

	Pending reserve(TrackSourcemap row) {
		return new Pending(register(row, 0, now().plusHours(1)), row);
	}

	/** 存储写入未得到确认，尚未尝试发布。回收任务可能已在上传期间移除了原登记。 */
	void uploadFailed(Pending pending) {
		try {
			if (jdbc.update("UPDATE track_sourcemap_gc SET gc_state = 1 WHERE id = ? AND gc_state = 0",
					pending.id()) == 1) {
				collect(pending.id(), false);
			} else {
				Long id = recoverUnpublished(pending);
				if (id != null) {
					collect(id, false);
				}
			}
		} catch (RuntimeException ex) {
			log.warn("符号表上传失败，回收延期 {}", pending.id());
		}
	}

	/** 预留已消失也可能是上次提交成功。按唯一业务键和对象坐标核对，避免回收仍在使用的版本。 */
	private Long recoverUnpublished(Pending pending) {
		var row = pending.row();
		Integer live = jdbc.queryForObject("SELECT count(*) FROM track_sourcemap"
			+ " WHERE app_key = ? AND app_release = ? AND filename = ? AND storage_platform = ?"
			+ " AND storage_key = ? AND is_deleted = 0", Integer.class, row.getAppKey(), row.getAppRelease(),
			row.getFilename(), row.getStoragePlatform(), row.getStorageKey());
		return live != null && live == 0 ? register(row, 1, now()) : null;
	}

	private long register(TrackSourcemap row, int state, LocalDateTime due) {
		long id = IdUtil.getSnowflakeNextId();
		jdbc.update("INSERT INTO track_sourcemap_gc"
			+ " (id, storage_platform, storage_base_path, storage_key, gc_state, due_at) VALUES (?, ?, ?, ?, ?, ?)",
			id, row.getStoragePlatform(), row.getStorageBasePath(), row.getStorageKey(), state, due);
		return id;
	}

	/** 删除预留相当于发布许可。回收任务抢先冻结时，本次写入不得再提交。 */
	void commit(Pending pending, TrackSourcemap previous, Runnable change) {
		Outcome outcome = tx.execute(status -> {
			if (pending != null && jdbc.update("DELETE FROM track_sourcemap_gc WHERE id = ? AND gc_state = 0",
					pending.id()) != 1) {
				// 上传比预留期限更久，原任务可能在对象可见前已完成。持久登记第二次回收。
				Long cleanup = recoverUnpublished(pending);
				return new Outcome(cleanup == null, cleanup);
			}
			change.run();
			return new Outcome(true, previous == null ? null : register(previous, 1, now()));
		});
		if (outcome.cleanupId() != null) {
			collect(outcome.cleanupId(), false);
		}
		if (!outcome.published()) {
			throw new ServiceException("符号表保存失败，请刷新后重试");
		}
	}

	/** 提交结果不确定时也只回收仍有登记的对象。领取后宕机，下轮可重试同一不可变键。 */
	void collect(long id, boolean expiredOnly) {
		try {
			LocalDateTime current = now();
			String sql = "UPDATE track_sourcemap_gc SET gc_state = 1, due_at = ? WHERE id = ?";
			int claimed = expiredOnly
				? jdbc.update(sql + " AND due_at <= ?", current.plusMinutes(5), id, current)
				: jdbc.update(sql, current.plusMinutes(5), id);
			if (claimed == 0) {
				return;
			}
			var rows = jdbc.query("SELECT storage_platform, storage_base_path, storage_key"
				+ " FROM track_sourcemap_gc WHERE id = ?", (rs, i) -> new Location(
					rs.getString(1), rs.getString(2), rs.getString(3)), id);
			for (var row : rows) {
				if (storage.delete(row.platform(), row.base(), row.path())) {
					jdbc.update("DELETE FROM track_sourcemap_gc WHERE id = ? AND gc_state = 1", id);
				} else {
					log.warn("符号表对象尚未删除，保留回收登记 {}", id);
				}
			}
		} catch (RuntimeException ex) {
			log.warn("符号表对象回收延期 {} {}", id, ex.getClass().getSimpleName());
		}
	}

	private record Location(String platform, String base, String path) {}

	private static LocalDateTime now() {
		return LocalDateTime.now(ZoneOffset.UTC);
	}

	@Scheduled(fixedDelay = 60000)
	public void tick() {
		if (!jobs.isSchedulingDisabled()) {
			jobs.withLock(TrackConstants.LOCK_NAME_PREFIX + "sourcemap-gc", this::sweep, 0);
		}
	}

	int sweep() {
		var due = jdbc.queryForList("SELECT id FROM track_sourcemap_gc WHERE due_at <= ? ORDER BY due_at, id LIMIT 100",
			Long.class, now());
		due.forEach(id -> collect(id, true));
		return due.size();
	}
}
