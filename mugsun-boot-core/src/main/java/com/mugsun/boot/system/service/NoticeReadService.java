package com.mugsun.boot.system.service;

import com.mugsun.boot.common.web.PageBounds;

import cn.hutool.core.util.IdUtil;
import com.mugsun.boot.config.BizTables;
import com.mugsun.boot.datascope.DataScopeContext;
import com.mugsun.boot.gen.DbDialects;
import com.mugsun.boot.gen.RuntimeSql;
import com.mugsun.boot.gen.SqlDialect;
import com.mugsun.boot.system.entity.SysNotice;
import com.mugsun.boot.system.entity.SysNoticeRead;
import com.mugsun.boot.system.mapper.SysNoticeMapper;
import com.mugsun.boot.system.mapper.SysNoticeReadMapper;
import com.mugsun.boot.system.mapper.SysNoticeScopeMapper;
import com.mugsun.boot.system.spi.OrgDirectoryPort;
import com.mugsun.boot.system.spi.UserProfile;
import com.mugsun.core.tool.exception.ServiceException;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.util.List;

/**
 * 按「谁在看」读公告：分页、最近几条、详情、未读数、标记已读、按标题找。
 *
 * <p>可见范围与 SysNoticeController 同口径：有公告管理权限的看全部，其他人看全员可见的，和点名给本人或本部门的。
 * 这里不读登录态，看的人由参数给，所以手机端、全局搜索和微服务版的内部接口用的是同一份。
 */
@Service
public class NoticeReadService implements NoticeTitleFinder {

	/** 不存在和看不到是同一个提示，免得有人挨个试编号 */
	private static final String NOT_FOUND = "通知不存在";

	private static final String[] LIST_COLUMNS = {
		"id", "tenant_id", "title", "category", "is_top", "release_time",
		"all_visible", "view_uv", "view_pv", "create_time", "update_time"
	};

	private final SysNoticeMapper noticeMapper;
	private final SysNoticeReadMapper readMapper;
	private final SysNoticeScopeMapper scopeMapper;
	private final OrgDirectoryPort orgDirectory;
	private final JdbcTemplate jdbc;

	public NoticeReadService(SysNoticeMapper noticeMapper, SysNoticeReadMapper readMapper,
							 SysNoticeScopeMapper scopeMapper, OrgDirectoryPort orgDirectory, DataSource dataSource) {
		this.noticeMapper = noticeMapper;
		this.readMapper = readMapper;
		this.scopeMapper = scopeMapper;
		this.orgDirectory = orgDirectory;
		this.jdbc = new JdbcTemplate(dataSource);
	}

	/** 看得到的公告分页：置顶在前、新的在前，带上这个人读没读过（列表剥离 content 大字段） */
	public Page<SysNotice> page(NoticeViewer viewer, long pageNum, long pageSize) {
		QueryWrapper query = visibleQuery(viewer).select(LIST_COLUMNS);
		query.orderBy("is_top", false).orderBy("id", false);
		Page<SysNotice> page = noticeMapper.paginate(PageBounds.num(pageNum), PageBounds.size(pageSize), query);
		fillReadFlag(viewer, page.getRecords());
		return page;
	}

	/** 看得到的公告里最近的几条，排序和 {@link #page} 一样（列表剥离 content 大字段） */
	public List<SysNotice> recent(NoticeViewer viewer, int limit) {
		QueryWrapper query = visibleQuery(viewer).select(LIST_COLUMNS);
		query.orderBy("is_top", false).orderBy("id", false).limit(limit);
		List<SysNotice> list = noticeMapper.selectListByQuery(query);
		fillReadFlag(viewer, list);
		return list;
	}

	/** 一条公告，带上这个人读没读过 */
	public SysNotice detail(NoticeViewer viewer, Long noticeId) {
		if (!visible(viewer, noticeId)) {
			throw new ServiceException(NOT_FOUND);
		}
		SysNotice notice = noticeMapper.selectOneById(noticeId);
		fillReadFlag(viewer, List.of(notice));
		return notice;
	}

	/** 看得到、还没读过的条数 */
	public long unreadCount(NoticeViewer viewer) {
		QueryWrapper query = visibleQuery(viewer);
		query.and("id not in (select notice_id from " + BizTables.of("sys_notice_read")
			+ " where is_deleted = 0 and user_id = ?)", viewer.userId());
		return noticeMapper.selectCountByQuery(query);
	}

	/** 标记已读，重复标记不出错：第一次读，阅读人数和阅读次数各加一；以后每次只加阅读次数 */
	@Transactional(rollbackFor = Exception.class)
	public void markRead(NoticeViewer viewer, Long noticeId) {
		if (!visible(viewer, noticeId)) {
			throw new ServiceException(NOT_FOUND);
		}
		long userId = viewer.userId();
		SqlDialect d = DbDialects.current();
		if (d.postgresFamily()) {
			boolean first = Boolean.TRUE.equals(jdbc.queryForObject(RuntimeSql.upsertNoticeReadPg(),
				Boolean.class, IdUtil.getSnowflakeNextId(), noticeId, userId));
			bumpViews(noticeId, first ? "view_pv = view_pv + 1, view_uv = view_uv + 1" : "view_pv = view_pv + 1");
			return;
		}

		// 非 PG 路径：先操作用户维度 sys_notice_read（避免一进事务就锁全员共享的 sys_notice 单行造成热点），
		// 若同用户并发首次阅读撞唯一索引则捕获 DuplicateKeyException 后改走当前读 UPDATE 累加，
		// 事务末尾再一次性更新 sys_notice 的 PV/UV，最大程度缩短单行写锁持有时间。
		boolean firstRead = false;
		if (jdbc.update(RuntimeSql.bumpNoticeRead(d), noticeId, userId) == 0) {
			try {
				jdbc.update(RuntimeSql.insertNoticeRead(d), IdUtil.getSnowflakeNextId(), noticeId, userId);
				firstRead = true;
			} catch (DuplicateKeyException dup) {
				if (jdbc.update(RuntimeSql.bumpNoticeRead(d), noticeId, userId) == 0) {
					throw dup;
				}
			}
		}
		bumpViews(noticeId, firstRead ? "view_pv = view_pv + 1, view_uv = view_uv + 1" : "view_pv = view_pv + 1");
	}

	private void bumpViews(Long noticeId, String counters) {
		if (jdbc.update("update " + BizTables.of("sys_notice") + " set " + counters
			+ " where id = ? and is_deleted = 0", noticeId) != 1) {
			throw new ServiceException(NOT_FOUND);
		}
	}

	@Override
	public List<String> titlesLike(NoticeViewer viewer, String keyword, int limit) {
		// 词是空的时候 like 条件会被框架丢掉，变成把看得到的全列出来，所以先挡住
		if (keyword == null || keyword.isBlank()) {
			return List.of();
		}
		QueryWrapper query = QueryWrapper.create().like("title", keyword).orderBy("id", false).limit(limit);
		applyVisibleScope(viewer, query);
		return noticeMapper.selectListByQuery(query).stream().map(SysNotice::getTitle).toList();
	}

	/** 这个人看不看得到这条公告；公告不存在也算看不到 */
	public boolean visible(NoticeViewer viewer, Long noticeId) {
		if (noticeId == null) {
			return false;
		}
		SysNotice notice = noticeMapper.selectOneById(noticeId);
		if (notice == null) {
			return false;
		}
		if (viewer.manage()) {
			return true;
		}
		if (Integer.valueOf(1).equals(notice.getAllVisible())) {
			return true;
		}
		Long deptId = deptIdOf(viewer.userId());
		return scopeMapper.selectCountByQuery(QueryWrapper.create().eq("notice_id", noticeId)
			.and("((scope_type = 1 and scope_id = ?) or (scope_type = 2 and scope_id = ?))",
				viewer.userId(), deptId == null ? -1L : deptId)) > 0;
	}

	private QueryWrapper visibleQuery(NoticeViewer viewer) {
		QueryWrapper query = QueryWrapper.create();
		applyVisibleScope(viewer, query);
		return query;
	}

	public void applyVisibleScope(NoticeViewer viewer, QueryWrapper query) {
		if (viewer.manage()) {
			return;
		}
		Long deptId = deptIdOf(viewer.userId());
		query.and("(all_visible = 1 or id in (select notice_id from "
			+ BizTables.of("sys_notice_scope")
			+ " where is_deleted = 0 and ((scope_type = 1 and scope_id = ?) or (scope_type = 2 and scope_id = ?))))",
			viewer.userId(), deptId == null ? -1L : deptId);
	}

	public void fillReadFlag(NoticeViewer viewer, List<SysNotice> notices) {
		if (notices.isEmpty()) {
			return;
		}
		List<Long> ids = notices.stream().map(SysNotice::getId).toList();
		List<Long> readIds = readMapper.selectListByQuery(
				QueryWrapper.create().eq("user_id", viewer.userId()).in("notice_id", ids))
			.stream().map(SysNoticeRead::getNoticeId).toList();
		notices.forEach(n -> n.setReadFlag(readIds.contains(n.getId())));
	}

	private Long deptIdOf(long userId) {
		DataScopeContext.Ctx ctx = DataScopeContext.current();
		if (ctx != null && Long.valueOf(userId).equals(ctx.userId()) && ctx.deptId() != null) {
			return ctx.deptId();
		}
		UserProfile user = orgDirectory.findUserById(userId);
		return user == null ? null : user.deptId();
	}
}
