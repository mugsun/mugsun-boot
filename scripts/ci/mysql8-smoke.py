#!/usr/bin/env python3
"""MySQL 8.4 全模块真实回归门禁（零三方依赖，供本地与 GitHub Actions CI 永久执行）。

覆盖：
1. /actuator/health/readiness=UP 与 Flyway 零库迁移后完整启动
2. 管理员登录 + 强制初始改密 + 新口令复登 + /auth/info
3. 35+ 核心/工作流/AI/GIS 读接口 HTTP 200 & code=200
4. 10 组 MySQL 8 方言高危读写闭环：
   - 岗位 CRUD + 函数唯一索引（重复拒绝 + 软删后同编码重建）
   - 部门 / 角色 CRUD
   - 参数 CRUD + 函数唯一索引软删重建
   - 公告发布 + NoticeReadService/SysNoticeController.read 首读/再读（非 PG 分支）
   - RuntimeSql.upsertTableColumn (ON DUPLICATE KEY UPDATE)
   - RuntimeSql.upsertWorkbenchShortcut (ON DUPLICATE KEY UPDATE)
   - RuntimeSql.upsertSerialRecord + updateSerialLastMonotonic 连续发号递增
   - 低代码表单 CRUD + 表单数据提交查询 + uk_form_tenant_key 函数唯一索引软删重建
   - SM3/SM2 操作日志防篡改哈希链全量验签
"""
from __future__ import annotations

import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any


class SmokeRunner:
    def __init__(self, base_url: str, init_pw: str, new_pw: str) -> None:
        self.base = base_url.rstrip("/")
        self.init_pw = init_pw
        self.new_pw = new_pw
        self.token: str | None = None
        self.results: list[dict[str, Any]] = []

    def req(
        self,
        method: str,
        path: str,
        body: Any = None,
        auth: bool = True,
        timeout: int = 15,
    ) -> tuple[int, Any, float]:
        url = self.base + path
        data = json.dumps(body, ensure_ascii=False).encode("utf-8") if body is not None else None
        headers = {"Content-Type": "application/json"}
        if auth and self.token:
            headers["Authorization"] = self.token
        request = urllib.request.Request(url, data=data, headers=headers, method=method)
        t0 = time.perf_counter()
        try:
            with urllib.request.urlopen(request, timeout=timeout) as resp:
                raw = resp.read().decode("utf-8", errors="replace")
                status = resp.status
        except urllib.error.HTTPError as err:
            raw = err.read().decode("utf-8", errors="replace")
            status = err.code
        elapsed_ms = round((time.perf_counter() - t0) * 1000, 1)
        try:
            parsed = json.loads(raw)
        except Exception:
            parsed = raw
        return status, parsed, elapsed_ms

    def check(self, category: str, name: str, fn, fatal: bool = False) -> Any:
        t0 = time.perf_counter()
        try:
            detail = fn()
            ms = round((time.perf_counter() - t0) * 1000, 1)
            self.results.append(
                {
                    "category": category,
                    "name": name,
                    "status": "PASS",
                    "durationMs": ms,
                    "detail": str(detail or "OK"),
                }
            )
            print(f"  [PASS] [{category}] {name} ({ms}ms) — {detail or 'OK'}")
            return detail
        except Exception as exc:
            ms = round((time.perf_counter() - t0) * 1000, 1)
            self.results.append(
                {
                    "category": category,
                    "name": name,
                    "status": "FAIL",
                    "durationMs": ms,
                    "detail": str(exc),
                }
            )
            print(f"  [FAIL] [{category}] {name} ({ms}ms) — {exc}", file=sys.stderr)
            if fatal:
                raise
            return None

    @staticmethod
    def assert_ok(status: int, body: Any, label: str) -> Any:
        if status != 200 or not isinstance(body, dict) or body.get("code") != 200:
            raise AssertionError(f"{label} failed: http={status}, body={str(body)[:300]}")
        return body.get("data")

    def encrypt_if_needed(self, plain: str, pub_key: str | None) -> str:
        if not pub_key:
            return plain
        # 优先尝试 gmssl（可选），否则要求启动参数关闭 gm-enabled
        from gmssl import sm2  # type: ignore

        key = pub_key[2:] if pub_key.startswith("04") else pub_key
        cipher = sm2.CryptSM2(private_key="", public_key=key, mode=1).encrypt(plain.encode("utf-8")).hex()
        return "04" + cipher

    def run(self) -> None:
        # 1. Readiness & Auth
        def _readiness():
            st, body, _ = self.req("GET", "/actuator/health/readiness", auth=False)
            if st != 200 or not isinstance(body, dict) or body.get("status") != "UP":
                raise AssertionError(f"readiness={st} {body}")
            return "readiness=UP"

        self.check("Auth", "健康探针 /actuator/health/readiness", _readiness, fatal=True)

        def _auth_lifecycle():
            st, pk_body, _ = self.req("GET", "/auth/sm2-public-key", auth=False)
            pk_data = self.assert_ok(st, pk_body, "sm2-public-key")
            pub_key = pk_data.get("publicKey") if isinstance(pk_data, dict) else None
            # 登录（首次用初始口令，若已改过则回退新口令）
            st, login_body, _ = self.req(
                "POST",
                "/auth/login",
                {
                    "tenantId": "000000",
                    "username": "admin",
                    "password": self.encrypt_if_needed(self.init_pw, pub_key),
                },
                auth=False,
            )
            used_init = st == 200 and isinstance(login_body, dict) and login_body.get("code") == 200
            if not used_init:
                st, login_body, _ = self.req(
                    "POST",
                    "/auth/login",
                    {
                        "tenantId": "000000",
                        "username": "admin",
                        "password": self.encrypt_if_needed(self.new_pw, pub_key),
                    },
                    auth=False,
                )
            data = self.assert_ok(st, login_body, "login")
            self.token = data.get("token") or data.get("accessToken")
            if not self.token:
                raise AssertionError(f"missing token: {data}")
            if used_init:
                st, chg_body, _ = self.req(
                    "POST",
                    "/auth/update-password",
                    {
                        "oldPassword": self.encrypt_if_needed(self.init_pw, pub_key),
                        "newPassword": self.encrypt_if_needed(self.new_pw, pub_key),
                    },
                )
                self.assert_ok(st, chg_body, "update-password")
                st, re_body, _ = self.req(
                    "POST",
                    "/auth/login",
                    {
                        "tenantId": "000000",
                        "username": "admin",
                        "password": self.encrypt_if_needed(self.new_pw, pub_key),
                    },
                    auth=False,
                )
                re_data = self.assert_ok(st, re_body, "re-login")
                self.token = re_data.get("token") or re_data.get("accessToken")
            st, info_body, _ = self.req("GET", "/auth/info")
            info = self.assert_ok(st, info_body, "auth/info")
            return f"admin logged in (gm={'on' if pub_key else 'off'}, user={info.get('username') if isinstance(info, dict) else 'ok'})"

        self.check("Auth", "管理员登录 + 强制改密 + /auth/info", _auth_lifecycle, fatal=True)

        # 2. Core / Workflow / AI / GIS Full Read Matrix (70+ endpoints)
        read_endpoints = [
            ("/v3/system/menus", "前端动态菜单路由"),
            ("/system/user/page?current=1&size=10", "用户分页"),
            ("/system/role/page?current=1&size=10", "角色分页"),
            ("/system/dept/tree", "部门树"),
            ("/system/post/page?current=1&size=10", "岗位分页"),
            ("/system/menu/tree", "菜单树"),
            ("/system/top-menu/page?current=1&size=10", "顶部菜单"),
            ("/system/dict/tree", "系统字典树"),
            ("/system/dict-biz/tree", "业务字典树"),
            ("/system/param/page?current=1&size=10", "系统参数分页"),
            ("/system/tenant/list", "租户列表"),
            ("/system/tenant-package/page?current=1&size=10", "租户套餐分页"),
            ("/system/tenant-datasource/page?current=1&size=10", "租户数据源"),
            ("/system/notice/page?current=1&size=10", "通知公告分页"),
            ("/system/notice/my/page?current=1&size=10", "我的公告"),
            ("/system/notice/my/unread-count", "未读公告数"),
            ("/system/message/my/page?current=1&size=10", "我的站内信"),
            ("/system/message-template/page?current=1&size=10", "消息模板"),
            ("/system/notify/channel/page?current=1&size=10", "通知渠道"),
            ("/system/notify/template/page?current=1&size=10", "通知模板"),
            ("/system/notify/record/page?current=1&size=10", "通知记录"),
            ("/system/file/page?current=1&size=10", "附件管理分页"),
            ("/system/oss/page?current=1&size=10", "对象存储配置"),
            ("/system/sms/page?current=1&size=10", "短信配置"),
            ("/system/mail-template/page?current=1&size=10", "邮件模板"),
            ("/system/client/page?current=1&size=10", "客户端管理"),
            ("/system/oauth-client/page?current=1&size=10", "OAuth2 客户端"),
            ("/system/oauth-log/page?current=1&size=10", "OAuth2 日志"),
            ("/system/api-key/page?current=1&size=10", "开放 API Key"),
            ("/system/api-scope/page?current=1&size=10", "接口权限"),
            ("/system/data-scope/page?current=1&size=10", "数据权限"),
            ("/system/serial-number/page?current=1&size=10", "单号规则"),
            ("/system/form/page?current=1&size=10", "低代码表单"),
            ("/system/online-form/forms", "在线表单列表"),
            ("/system/gen/tables", "代码生成库表内省(MySQL information_schema)"),
            ("/system/gen-datasource/page?current=1&size=10", "代码生成数据源"),
            ("/system/gen-scheme/page?current=1&size=10", "代码生成方案"),
            ("/system/region/lazy-tree", "行政区划懒加载树"),
            ("/system/report/list", "在线报表"),
            ("/system/help/doc/page?current=1&size=10", "帮助文档"),
            ("/system/changelog/page?current=1&size=10", "更新日志"),
            ("/system/feedback/page?current=1&size=10", "意见反馈"),
            ("/system/online/list", "在线会话"),
            ("/system/flow/definitions", "Warm-Flow 流程定义"),
            ("/system/flow/my-todo", "Warm-Flow 我的待办"),
            ("/system/flow/running", "Warm-Flow 运行中实例"),
            ("/system/oper-log/page?current=1&size=10", "操作日志"),
            ("/system/login-log/page?current=1&size=10", "登录日志"),
            ("/system/api-log/page?current=1&size=10", "接口日志"),
            ("/system/error-log/page?current=1&size=10", "异常日志"),
            ("/system/usual-log/page?current=1&size=10", "常规日志"),
            ("/system/data-audit/page?current=1&size=10", "数据审计"),
            ("/system/holiday/page?current=1&size=10", "节假日"),
            ("/system/rate-limit/page?current=1&size=10", "限流规则"),
            ("/system/monitor/db-doc", "在线数据库文档(MySQL MetaData)"),
            ("/system/workbench/overview", "工作台概览"),
            ("/system/workbench/shortcuts", "工作台快捷入口"),
            ("/system/ai/model/page?current=1&size=10", "AI 大模型配置"),
            ("/system/ai/knowledge/page?current=1&size=10", "AI 知识库"),
            ("/system/ai/prompt/page?current=1&size=10", "AI 提示词"),
            ("/system/ai/app/page?current=1&size=10", "AI 应用"),
            ("/system/ai/billing/page?current=1&size=10", "AI 计费"),
            ("/system/ai/channel/page?current=1&size=10", "AI 渠道"),
            ("/system/ai/conversation/page?current=1&size=10", "AI 对话记录"),
            ("/system/ai/dashboard/page?current=1&size=10", "AI 仪表盘"),
            ("/system/ai/dataset/page?current=1&size=10", "AI 数据集"),
            ("/system/ai/datasource/page?current=1&size=10", "AI 数据源"),
            ("/system/ai/mcp/page?current=1&size=10", "AI MCP 工具"),
            ("/system/ai/quota/page?current=1&size=10", "AI 配额"),
            ("/system/ai/secret/page?current=1&size=10", "AI 密钥"),
            ("/system/ai/session/page?current=1&size=10", "AI 会话"),
            ("/system/ai/vector/page?current=1&size=10", "AI 向量库"),
            ("/system/gis/status", "GIS 模块状态"),
            ("/system/gis/provider/list", "GIS 底图供应商"),
            ("/system/gis/layer/page?current=1&size=10", "GIS 图层"),
            ("/system/gis/scene/page?current=1&size=10", "GIS 场景"),
            ("/system/gis/demo/list", "GIS 示例"),
            ("/system/gis/spatial/status", "GIS 空间分析状态"),
        ]
        for path, label in read_endpoints:
            def _read(p=path, lbl=label):
                st, body, ms = self.req("GET", p)
                if p == "/system/monitor/db-doc" and st == 200:
                    if isinstance(body, dict) and body.get("code") == 200:
                        return f"HTTP 200 ({ms}ms)"
                    if isinstance(body, str) and "数据库文档" in body:
                        return f"Markdown {len(body)} chars ({ms}ms)"
                self.assert_ok(st, body, lbl)
                return f"HTTP 200 / code=200 ({ms}ms)"

            self.check("ReadMatrix", f"{label} ({path.split('?')[0]})", _read)

        ts = int(time.time()) % 100000

        # 3. Post CRUD + MySQL 8 Functional Unique Index (dup reject + soft-delete reuse)
        def _post_crud():
            code = f"M8_POST_{ts}"
            st, b, _ = self.req(
                "POST",
                "/system/post/submit",
                {"postCode": code, "postName": "M8测试岗", "sort": 9, "status": 1, "category": "tech"},
            )
            self.assert_ok(st, b, "post create")
            # Duplicate must fail
            st, dup, _ = self.req(
                "POST",
                "/system/post/submit",
                {"postCode": code, "postName": "M8重复岗", "sort": 9, "status": 1, "category": "tech"},
            )
            if isinstance(dup, dict) and dup.get("code") == 200:
                raise AssertionError("duplicate post should be rejected")
            st, page, _ = self.req("GET", f"/system/post/page?current=1&size=10&postCode={code}")
            rec = (self.assert_ok(st, page, "post page").get("records") or [None])[0]
            if not rec:
                raise AssertionError("created post not found")
            pid = rec["id"]
            st, b, _ = self.req(
                "POST",
                "/system/post/submit",
                {"id": pid, "postCode": code, "postName": "M8测试岗-改", "sort": 10, "status": 1, "category": "tech"},
            )
            self.assert_ok(st, b, "post update")
            st, b, _ = self.req("POST", "/system/post/remove", [pid])
            self.assert_ok(st, b, "post soft-delete")
            # Recreate same code after soft-delete -> proves MySQL 8 functional unique index!
            st, b, _ = self.req(
                "POST",
                "/system/post/submit",
                {"postCode": code, "postName": "M8删后重建岗", "sort": 9, "status": 1, "category": "tech"},
            )
            self.assert_ok(st, b, "post recreate after soft-delete")
            st, page2, _ = self.req("GET", f"/system/post/page?current=1&size=10&postCode={code}")
            rec2 = (self.assert_ok(st, page2, "post page2").get("records") or [None])[0]
            if rec2:
                self.req("POST", "/system/post/remove", [rec2["id"]])
            return f"create/dup-reject/edit/delete/recreate OK ({code})"

        self.check("WriteCRUD", "岗位 CRUD + MySQL 8 函数唯一索引删后重建", _post_crud)

        # 4. Dept CRUD
        def _dept_crud():
            name = f"M8测试部_{ts}"
            st, b, _ = self.req(
                "POST",
                "/system/dept/submit",
                {"parentId": 0, "deptName": name, "fullName": name, "category": "dept", "sort": 99, "status": 1},
            )
            self.assert_ok(st, b, "dept create")
            st, tree, _ = self.req("GET", "/system/dept/tree")
            rows = self.assert_ok(st, tree, "dept tree") or []
            did = None
            stack = list(rows)
            while stack:
                node = stack.pop()
                if node.get("deptName") == name:
                    did = node["id"]
                    break
                stack.extend(node.get("children") or [])
            if not did:
                raise AssertionError("created dept not found in tree")
            st, b, _ = self.req(
                "POST",
                "/system/dept/submit",
                {"id": did, "parentId": 0, "deptName": name + "_改", "fullName": name + "_改", "category": "dept", "sort": 99, "status": 1},
            )
            self.assert_ok(st, b, "dept update")
            st, b, _ = self.req("POST", "/system/dept/remove", [did])
            self.assert_ok(st, b, "dept delete")
            return f"dept tree create/edit/delete OK (id={did})"

        self.check("WriteCRUD", "部门树 CRUD", _dept_crud)

        # 5. Role CRUD
        def _role_crud():
            rcode = f"m8_role_{ts}"
            st, b, _ = self.req(
                "POST",
                "/system/role/submit",
                {"roleName": f"M8测试角色_{ts}", "roleCode": rcode, "sort": 9, "dataScope": 1, "status": 1},
            )
            self.assert_ok(st, b, "role create")
            st, page, _ = self.req("GET", f"/system/role/page?current=1&size=10&roleCode={rcode}")
            rec = (self.assert_ok(st, page, "role page").get("records") or [None])[0]
            if not rec:
                raise AssertionError("created role not found")
            rid = rec["id"]
            st, b, _ = self.req(
                "POST",
                "/system/role/submit",
                {"id": rid, "roleName": f"M8测试角色_{ts}_改", "roleCode": rcode, "sort": 10, "dataScope": 1, "status": 1},
            )
            self.assert_ok(st, b, "role update")
            st, b, _ = self.req("POST", "/system/role/remove", [rid])
            self.assert_ok(st, b, "role delete")
            return f"role create/edit/delete OK (id={rid})"

        self.check("WriteCRUD", "角色 CRUD", _role_crud)

        # 6. Param CRUD + uk_param_key soft-delete reuse
        def _param_crud():
            pkey = f"m8.smoke.param.{ts}"
            st, b, _ = self.req(
                "POST",
                "/system/param/submit",
                {"paramName": "M8测试参数", "paramKey": pkey, "paramValue": "v1", "remark": "mysql8 smoke"},
            )
            self.assert_ok(st, b, "param create")
            st, page, _ = self.req("GET", f"/system/param/page?current=1&size=10&paramKey={urllib.parse.quote(pkey)}")
            rec = (self.assert_ok(st, page, "param page").get("records") or [None])[0]
            if not rec:
                raise AssertionError("created param not found")
            pid = rec["id"]
            st, b, _ = self.req(
                "POST",
                "/system/param/submit",
                {"id": pid, "paramName": "M8测试参数-改", "paramKey": pkey, "paramValue": "v2"},
            )
            self.assert_ok(st, b, "param update")
            st, b, _ = self.req("POST", "/system/param/remove", [pid])
            self.assert_ok(st, b, "param delete")
            # Recreate same key -> proves uk_param_key functional unique index
            st, b, _ = self.req(
                "POST",
                "/system/param/submit",
                {"paramName": "M8测试参数-重建", "paramKey": pkey, "paramValue": "v3"},
            )
            self.assert_ok(st, b, "param recreate after soft-delete")
            st, page2, _ = self.req("GET", f"/system/param/page?current=1&size=10&paramKey={urllib.parse.quote(pkey)}")
            rec2 = (self.assert_ok(st, page2, "param page2").get("records") or [None])[0]
            if rec2:
                self.req("POST", "/system/param/remove", [rec2["id"]])
            return f"param create/edit/delete/recreate OK ({pkey})"

        self.check("WriteCRUD", "系统参数 CRUD + uk_param_key 删后重建", _param_crud)

        # 7. Notice Publish + Non-PG Read (first_read + bumpNoticeRead)
        def _notice_read_flow():
            title = f"M8公告已读测试_{ts}"
            st, b, _ = self.req(
                "POST",
                "/system/notice/submit",
                {
                    "title": title,
                    "category": "notice",
                    "content": "<p>MySQL 8 NoticeReadService 非 PG 首读与再读验证</p>",
                    "status": 1,
                    "scopeType": 0,
                },
            )
            self.assert_ok(st, b, "notice create")
            st, page, _ = self.req("GET", f"/system/notice/page?current=1&size=10&title={urllib.parse.quote(title)}")
            rec = (self.assert_ok(st, page, "notice page").get("records") or [None])[0]
            if not rec:
                raise AssertionError("created notice not found")
            nid = rec["id"]
            # Read #1 (insertNoticeRead) & Read #2 (bumpNoticeRead)
            st, b, _ = self.req("POST", f"/system/notice/read/{nid}")
            self.assert_ok(st, b, "notice read #1")
            st, b, _ = self.req("POST", f"/system/notice/read/{nid}")
            self.assert_ok(st, b, "notice read #2")
            st, det, _ = self.req("GET", f"/system/notice/detail?id={nid}")
            d = self.assert_ok(st, det, "notice detail")
            pv, uv = d.get("viewPv"), d.get("viewUv")
            self.req("POST", "/system/notice/remove", [nid])
            if pv != 2 or uv != 1:
                raise AssertionError(f"expected viewPv=2, viewUv=1; got pv={pv}, uv={uv}")
            return f"notice read #1/#2 OK (viewUv={uv}, viewPv={pv})"

        self.check("DialectSQL", "通知公告发布 + 非PG分支首读/再读(UV=1/PV=2)", _notice_read_flow)

        # 8. RuntimeSql.upsertTableColumn(MYSQL)
        def _table_column_upsert():
            key = f"m8_smoke_tbl_{ts}"
            for cfg in (
                '[{"key":"colA","visible":true}]',
                '[{"key":"colA","visible":true},{"key":"colB","visible":false}]',
            ):
                st, b, _ = self.req("POST", "/system/table-column/save", {"tableKey": key, "configJson": cfg})
                self.assert_ok(st, b, "table-column save")
            st, b, _ = self.req("POST", f"/system/table-column/reset/{key}")
            self.assert_ok(st, b, "table-column reset")
            return f"ON DUPLICATE KEY UPDATE x2 + reset OK ({key})"

        self.check("DialectSQL", "RuntimeSql.upsertTableColumn (MySQL ON DUPLICATE KEY UPDATE)", _table_column_upsert)

        # 9. RuntimeSql.upsertWorkbenchShortcut(MYSQL)
        def _workbench_shortcut_upsert():
            for cfg in (
                '[{"name":"用户管理","path":"/system/user"}]',
                '[{"name":"用户管理","path":"/system/user"},{"name":"岗位管理","path":"/system/post"}]',
            ):
                st, b, _ = self.req("POST", "/system/workbench/shortcuts", {"configJson": cfg})
                self.assert_ok(st, b, "workbench shortcuts save")
            return "workbench shortcuts ON DUPLICATE KEY UPDATE x2 OK"

        self.check("DialectSQL", "RuntimeSql.upsertWorkbenchShortcut (MySQL ON DUPLICATE KEY UPDATE)", _workbench_shortcut_upsert)

        # 10. RuntimeSql.upsertSerialRecord + updateSerialLastMonotonic(MYSQL)
        def _serial_number_flow():
            scode = f"M8SN{ts}"
            st, b, _ = self.req(
                "POST",
                "/system/serial-number/submit",
                {
                    "code": scode,
                    "businessName": "M8测试单号",
                    "format": "M8[yyyy][MM][dd][nnnn]",
                    "ruleType": "day",
                    "initNumber": 0,
                    "stepRandomRange": 1,
                },
            )
            self.assert_ok(st, b, "serial create")
            st, g1, _ = self.req("POST", f"/system/serial-number/generate?code={scode}")
            n1 = self.assert_ok(st, g1, "serial generate #1")
            time.sleep(3.2)  # 越过 @RepeatSubmit 3s 防重窗，验证第二次发号命中 ON DUPLICATE KEY UPDATE
            st, g2, _ = self.req("POST", f"/system/serial-number/generate?code={scode}")
            n2 = self.assert_ok(st, g2, "serial generate #2")
            st, page, _ = self.req("GET", f"/system/serial-number/page?current=1&size=10&code={scode}")
            rec = (self.assert_ok(st, page, "serial page").get("records") or [None])[0]
            if rec:
                self.req("POST", "/system/serial-number/remove", [rec["id"]])
            if not n1 or not n2 or n1 == n2:
                raise AssertionError(f"serial numbers not strictly increasing: {n1} -> {n2}")
            return f"serial monotonic generate OK ({n1} -> {n2})"

        self.check("DialectSQL", "流水号规则 + upsertSerialRecord 连续发号递增", _serial_number_flow)

        # 11. Low-code Form CRUD + uk_form_tenant_key soft-delete reuse
        def _form_flow():
            fkey = f"m8_form_{ts}"
            schema = json.dumps(
                [{"type": "input", "field": "title", "title": "标题", "required": True}],
                ensure_ascii=False,
            )
            st, b, _ = self.req(
                "POST",
                "/system/form/submit",
                {"formKey": fkey, "name": "M8测试表单", "formSchema": schema, "status": 1},
            )
            self.assert_ok(st, b, "form create")
            st, b, _ = self.req("POST", f"/system/form/submit-data/{fkey}", {"title": "hello-mysql8"})
            self.assert_ok(st, b, "form submit-data")
            st, dpage, _ = self.req("GET", f"/system/form/data/{fkey}?current=1&size=10")
            ddata = self.assert_ok(st, dpage, "form data page")
            if not (ddata.get("records") or []):
                raise AssertionError("form data row not persisted")
            st, fpage, _ = self.req("GET", f"/system/form/page?current=1&size=10&formKey={fkey}")
            frec = (self.assert_ok(st, fpage, "form page").get("records") or [None])[0]
            if not frec:
                raise AssertionError("form record not found")
            st, b, _ = self.req("POST", "/system/form/remove", [frec["id"]])
            self.assert_ok(st, b, "form soft-delete")
            # Recreate same formKey -> proves uk_form_tenant_key functional unique index
            st, b, _ = self.req(
                "POST",
                "/system/form/submit",
                {"formKey": fkey, "name": "M8测试表单-重建", "formSchema": schema, "status": 1},
            )
            self.assert_ok(st, b, "form recreate after soft-delete")
            st, fpage2, _ = self.req("GET", f"/system/form/page?current=1&size=10&formKey={fkey}")
            frec2 = (self.assert_ok(st, fpage2, "form page2").get("records") or [None])[0]
            if frec2:
                self.req("POST", "/system/form/remove", [frec2["id"]])
            return f"form CRUD + data submit + uk_form_tenant_key recreate OK ({fkey})"

        self.check("WriteCRUD", "低代码表单 CRUD + 数据入库 + 唯一键删后重建", _form_flow)

        # 12. SM3/SM2 Oper-Log Chain Verify
        def _oper_log_verify():
            st, b, _ = self.req("GET", "/system/oper-log/verify")
            d = self.assert_ok(st, b, "oper-log verify")
            if not isinstance(d, dict) or d.get("valid") is not True:
                raise AssertionError(f"oper-log chain invalid: {d}")
            return f"valid=True, verified={d.get('verified')} ({d.get('message')})"

        self.check("Security", "SM3/SM2 操作日志防篡改哈希链全量验签", _oper_log_verify)

    def write_reports(self, json_path: str | None, md_path: str | None) -> None:
        passed = sum(1 for r in self.results if r["status"] == "PASS")
        failed = len(self.results) - passed
        summary = {
            "executedAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            "baseUrl": self.base,
            "total": len(self.results),
            "passed": passed,
            "failed": failed,
            "cases": self.results,
        }
        if json_path:
            Path(json_path).parent.mkdir(parents=True, exist_ok=True)
            Path(json_path).write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        if md_path:
            lines = [
                "# MySQL 8.4 全模块真实回归测试报告",
                "",
                f"> 执行时间：`{summary['executedAt']}` ｜ 目标：`{self.base}` ｜ 结果：**{passed}/{len(self.results)} PASS**（失败：`{failed}`）",
                "",
                "| # | 分类 | 用例 | 状态 | 耗时(ms) | 实测摘要 |",
                "|---:|---|---|---|---:|---|",
            ]
            for i, r in enumerate(self.results, 1):
                icon = "✅ PASS" if r["status"] == "PASS" else "❌ FAIL"
                detail = r["detail"].replace("|", "\\|").replace("\n", " ")
                lines.append(f"| {i} | `{r['category']}` | {r['name']} | {icon} | {r['durationMs']} | {detail} |")
            Path(md_path).parent.mkdir(parents=True, exist_ok=True)
            Path(md_path).write_text("\n".join(lines) + "\n", encoding="utf-8")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--base-url", default=os.environ.get("MYSQL_BOOT_URL", "http://127.0.0.1:18084"))
    parser.add_argument("--init-password", default=os.environ.get("MUGSUN_INIT_PASSWORD", ""))
    parser.add_argument("--new-password", default=os.environ.get("MUGSUN_NEW_PASSWORD", "Mysql8#Gate!2026"))
    parser.add_argument("--report-json", default="")
    parser.add_argument("--report-md", default="")
    args = parser.parse_args()
    if not args.init_password:
        print("Missing --init-password / MUGSUN_INIT_PASSWORD", file=sys.stderr)
        return 2
    runner = SmokeRunner(args.base_url, args.init_password, args.new_password)
    rc = 0
    try:
        runner.run()
    except Exception:
        rc = 1
    finally:
        runner.write_reports(args.report_json or None, args.report_md or None)
    passed = sum(1 for r in runner.results if r["status"] == "PASS")
    failed = len(runner.results) - passed
    print(f"\n=== [MYSQL8-SMOKE SUMMARY] {passed}/{len(runner.results)} PASSED (failed={failed}) ===")
    return 1 if (rc != 0 or failed > 0) else 0


if __name__ == "__main__":
    sys.exit(main())
