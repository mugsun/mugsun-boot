"""已发布迁移守卫的回归测试：在临时 git 仓库里跑真实脚本。"""
import hashlib, os, re, shutil, subprocess, sys, tempfile, unittest

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
if not __package__:
    sys.path.insert(0, ROOT)
from scripts import pg_to_dm
from scripts.pg_sql import rewrite_partial_indexes

ZERO = "0" * 40
EMPTY_TREE = "4b825dc642cb6eb9a060e54bf8d69288fbee4904"
# 清单路径以守卫脚本里的 MANIFEST= 为准，换清单时这里不用跟着改
with open(os.path.join(ROOT, "scripts", "check-released-migrations.sh"), encoding="utf-8") as _f:
    MANIFEST = re.search(r"^MANIFEST=(\S+)", _f.read(), re.M).group(1)


def sh(cwd, *args, env=None, check=True):
    return subprocess.run(args, cwd=cwd, env=env, check=check, text=True, capture_output=True)


class ConverterCompatibilityTest(unittest.TestCase):
    def test_direct_file_imports_without_repository_on_sys_path(self):
        # 每个脚本用独立进程加载，避免另一个脚本已导入的模块掩盖路径错误。
        loader = """
import importlib.util, sys
from pathlib import Path
path = Path(sys.argv[1])
spec = importlib.util.spec_from_file_location(path.stem, path)
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)
assert "CASE WHEN a = 0 THEN a END" in module.convert("CREATE UNIQUE INDEX i ON t (a) WHERE a = 0;")
"""
        for name in ("pg_to_dm.py", "pg_to_opengauss.py"):
            with self.subTest(name=name):
                path = os.path.join(ROOT, "scripts", name)
                result = sh(ROOT, sys.executable, "-I", "-c", loader, path, check=False)
                self.assertEqual(result.returncode, 0, result.stderr)

    def test_only_partial_index_changes(self):
        prefix = (
            "-- CREATE INDEX i ON t (a) WHERE a = 0;\n"
            "/* CREATE UNIQUE INDEX j ON t (b) WHERE b = 0; */\n"
            "CREATE UNIQUE INDEX k ON t USING btree (lower(a),  b DESC);\n"
        )
        suffix = "\nCREATE INDEX n ON t (b);"
        sql = prefix + "CREATE UNIQUE INDEX m ON t (a) WHERE (is_deleted = 0);" + suffix
        for parens in (False, True):
            with self.subTest(parenthesize=parens):
                key = "CASE WHEN (is_deleted = 0) THEN a END"
                if parens:
                    key = f"({key})"
                self.assertEqual(rewrite_partial_indexes(sql, parenthesize=parens),
                                 prefix + f"CREATE UNIQUE INDEX m ON t ({key});" + suffix)

    def test_inline_comments_survive_once_for_composite_index(self):
        sql = "CREATE UNIQUE INDEX i ON t (a, /* k */ b) WHERE a = 0 -- p\n AND b = 0;"
        out = rewrite_partial_indexes(sql, parenthesize=True)
        self.assertEqual(out.count("/* k */"), 1)
        self.assertEqual(out.count("-- p\n"), 1)
        self.assertEqual(out.count("CASE WHEN a = 0 AND b = 0 THEN"), 2)
        self.assertEqual(rewrite_partial_indexes(out, parenthesize=True), out)


class DmPartialIndexTest(unittest.TestCase):
    def assertConversion(self, source, expected):
        out = pg_to_dm.convert(source)
        self.assertEqual(out, pg_to_dm.HEADER + expected + "\n")
        self.assertEqual(pg_to_dm.convert(out), out)

    def test_comment_cannot_swallow_following_statement(self):
        for newline in ("\n", "\r\n"):
            prefix = "-- IF NOT EXISTS" + newline
            for stmt, expected in (
                ("CREATE UNIQUE INDEX i ON t (a) WHERE is_deleted = 0;",
                 "CREATE UNIQUE INDEX i ON t (CASE WHEN is_deleted = 0 THEN a END);"),
                ("INSERT INTO t (a) VALUES (1);", "INSERT INTO t (a) VALUES (1);"),
            ):
                with self.subTest(newline=newline, stmt=stmt):
                    source = prefix + stmt + newline
                    self.assertEqual(pg_to_dm.drop_if_not_exists(source), prefix + expected + newline)
                    self.assertConversion(source, prefix + expected)

    def test_ddl_keywords_in_predicate_literals_are_verbatim(self):
        for label in ("IF NOT EXISTS x", "IF EXISTS y", "x USING btree"):
            with self.subTest(label=label):
                self.assertConversion(
                    f"CREATE UNIQUE INDEX i ON t (a) WHERE label = '{label}';",
                    f"CREATE UNIQUE INDEX i ON t (CASE WHEN label = '{label}' THEN a END);",
                )

    def test_ddl_substitutions_only_touch_code(self):
        for text in ("IF NOT EXISTS x", "IF EXISTS y", "x USING btree", "CREATE INDEX UNIQUE",
                     "ALTER TABLE t ADD COLUMN a", "ALTER TABLE t ALTER COLUMN a TYPE INT"):
            with self.subTest(text=text):
                sql = f"""-- {text}\n/* {text} */ SELECT '{text}', "{text}";"""
                self.assertEqual(pg_to_dm.drop_if_not_exists(sql), sql)
        self.assertEqual(
            pg_to_dm.drop_if_not_exists(
                "DROP INDEX IF EXISTS\r\ni;\nCREATE INDEX UNIQUE IF NOT EXISTS\nj ON t\n"
                "USING btree (a);\nALTER TABLE t ADD COLUMN b INT;\nALTER TABLE t ALTER COLUMN a TYPE INT;"
            ),
            "DROP INDEX \r\ni;\nCREATE UNIQUE INDEX \nj ON t\n"
            "(a);\nALTER TABLE t ADD b INT;\nALTER TABLE t MODIFY a INT;",
        )

    def test_multiline_index_options_keep_line_breaks(self):
        self.assertEqual(
            pg_to_dm.drop_if_not_exists(
                "CREATE UNIQUE INDEX IF NOT\r\nEXISTS i ON t\nUSING btree (a) WHERE a = 0;"
            ),
            "CREATE UNIQUE INDEX \r\ni ON t\n(CASE WHEN a = 0 THEN a END);",
        )

    def test_block_comments_in_index_header(self):
        for head, expected in (
            ("CREATE UNIQUE /* c */ INDEX i ON t", "CREATE UNIQUE /* c */ INDEX i ON t"),
            ("CREATE UNIQUE INDEX i ON t /* c */ USING btree", "CREATE UNIQUE INDEX i ON t /* c */"),
        ):
            with self.subTest(head=head):
                self.assertConversion(
                    head + " (a) WHERE is_deleted = 0;",
                    expected + " (CASE WHEN is_deleted = 0 THEN a END);",
                )

    def test_live_unique_single_and_composite(self):
        self.assertConversion(
            "CREATE UNIQUE INDEX i ON t (a) WHERE is_deleted = 0;",
            "CREATE UNIQUE INDEX i ON t (CASE WHEN is_deleted = 0 THEN a END);",
        )
        self.assertConversion(
            "CREATE UNIQUE INDEX i ON t (a, b) WHERE is_deleted = 0;",
            "CREATE UNIQUE INDEX i ON t (CASE WHEN is_deleted = 0 THEN a END, "
            "CASE WHEN is_deleted = 0 THEN b END);",
        )

    def test_multiline_phone_predicate_applies_to_each_key(self):
        self.assertConversion(
            "CREATE UNIQUE INDEX IF NOT EXISTS i ON t (\n a, phone\n)\n"
            "WHERE is_deleted = 0\n  AND phone IS NOT NULL\n  AND phone <> '';",
            "CREATE UNIQUE INDEX i ON t ("
            "CASE WHEN is_deleted = 0 AND phone IS NOT NULL AND phone <> '' THEN a END, "
            "CASE WHEN is_deleted = 0 AND phone IS NOT NULL AND phone <> '' THEN phone END);",
        )

    def test_not_null_preserves_unique(self):
        self.assertConversion(
            "CREATE UNIQUE INDEX i ON t (a) WHERE a IS NOT NULL;",
            "CREATE UNIQUE INDEX i ON t (CASE WHEN a IS NOT NULL THEN a END);",
        )

    def test_plain_index_only_drops_predicate(self):
        self.assertConversion(
            "CREATE INDEX i ON t (lower(a), b DESC) WHERE a IS NOT NULL\n AND b = 0;",
            "CREATE INDEX i ON t (lower(a), b DESC);",
        )

    def test_btree_expressions_and_sort_modifiers(self):
        self.assertConversion(
            'CREATE UNIQUE INDEX i ON t USING btree (lower(coalesce("a,b", b)) DESC '
            'NULLS LAST, "c" ASC, d NULLS FIRST) WHERE b = 0;',
            'CREATE UNIQUE INDEX i ON t (CASE WHEN b = 0 THEN lower(coalesce("a,b", b)) END DESC NULLS LAST, '
            'CASE WHEN b = 0 THEN "c" END ASC, CASE WHEN b = 0 THEN d END NULLS FIRST);',
        )

    def test_quoted_names_and_values_are_not_types(self):
        self.assertConversion(
            """CREATE UNIQUE INDEX i ON t ("text") WHERE b = 'TRUE';""",
            """CREATE UNIQUE INDEX i ON t (CASE WHEN b = 'TRUE' THEN "text" END);""",
        )

    def test_quoted_predicate_and_adjacent_full_index(self):
        self.assertConversion(
            "CREATE UNIQUE INDEX i ON t (a) WHERE b = 'v;  1''s';\n\n"
            "CREATE UNIQUE INDEX j ON t (b);",
            "CREATE UNIQUE INDEX i ON t (CASE WHEN b = 'v;  1''s' THEN a END);\n\n"
            "CREATE UNIQUE INDEX j ON t (b);",
        )


class GuardTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.origin = os.path.join(self.tmp, "origin.git")
        self.repo = os.path.join(self.tmp, "repo")
        sh(self.tmp, "git", "init", "-q", "--bare", "-b", "main", self.origin)
        sh(self.tmp, "git", "clone", "-q", self.origin, self.repo)
        for k, v in (("user.name", "t"), ("user.email", "t@t"), ("commit.gpgsign", "false")):
            sh(self.repo, "git", "config", k, v)
        os.makedirs(os.path.join(self.repo, "scripts", "ci"))
        os.makedirs(os.path.join(self.repo, "db", "migration"))
        for f in ("scripts/check-released-migrations.sh", "scripts/ci/resolve-migration-base.sh"):
            shutil.copy(os.path.join(ROOT, f), os.path.join(self.repo, f))
        self.mig = "db/migration/V1__init.sql"
        self.write(self.mig, "create table t(id int);\n")
        with open(os.path.join(self.repo, self.mig), "rb") as _mig_f:
            digest = hashlib.sha256(_mig_f.read()).hexdigest()
        out = f"{digest}  {self.mig}\n"
        os.makedirs(os.path.dirname(os.path.join(self.repo, MANIFEST)), exist_ok=True)
        self.write(MANIFEST, out)
        self.commit("init")
        sh(self.repo, "git", "push", "-q", "origin", "main")
        self.main_sha = self.head()

    def tearDown(self):
        shutil.rmtree(self.tmp)

    def write(self, rel, text):
        with open(os.path.join(self.repo, rel), "w") as f:
            f.write(text)

    def commit(self, msg):
        sh(self.repo, "git", "add", "-A")
        sh(self.repo, "git", "commit", "-qm", msg)

    def head(self):
        return sh(self.repo, "git", "rev-parse", "HEAD").stdout.strip()

    def resolve(self, **env):
        e = dict(os.environ, **env)
        return sh(self.repo, "scripts/ci/resolve-migration-base.sh", env=e, check=False)

    def guard(self, base):
        e = dict(os.environ)
        e.pop("BASE_SHA", None)
        if base is not None:
            e["BASE_SHA"] = base
        return sh(self.repo, "scripts/check-released-migrations.sh", env=e, check=False)

    def test_modified_released_migration_fails(self):
        sh(self.repo, "git", "checkout", "-qb", "feat")
        self.write(self.mig, "create table t(id bigint);\n")
        self.commit("edit released")
        r = self.resolve(EVENT_NAME="push", REF_NAME="feat")
        self.assertEqual(r.returncode, 0, r.stderr)
        g = self.guard(r.stdout.strip())
        self.assertNotEqual(g.returncode, 0)
        self.assertIn("已发布迁移被修改", g.stdout)

    def test_main_push_zero_before_single_orphan_commit_uses_empty_tree(self):
        r = self.resolve(EVENT_NAME="push", REF_NAME="main", PUSH_BEFORE=ZERO)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(r.stdout.strip(), EMPTY_TREE)
        g = self.guard(r.stdout.strip())
        self.assertEqual(g.returncode, 0, g.stdout + g.stderr)
        # 位置参数传入 EMPTY_TREE 同样通过
        e = dict(os.environ)
        e.pop("BASE_SHA", None)
        g2 = sh(self.repo, "scripts/check-released-migrations.sh", EMPTY_TREE, env=e, check=False)
        self.assertEqual(g2.returncode, 0, g2.stdout + g2.stderr)

    def test_main_push_zero_before_fails_on_multi_commit_repo(self):
        self.write("README.md", "second commit\n")
        self.commit("second")
        r = self.resolve(EVENT_NAME="push", REF_NAME="main", PUSH_BEFORE=ZERO)
        self.assertNotEqual(r.returncode, 0)
        self.assertEqual(r.stdout.strip(), "")

    def test_main_push_unreachable_before_fails(self):
        r = self.resolve(EVENT_NAME="push", REF_NAME="main", PUSH_BEFORE="1" * 40)
        self.assertNotEqual(r.returncode, 0)

    def test_empty_base_fails(self):
        self.assertNotEqual(self.guard(None).returncode, 0)
        self.assertNotEqual(self.guard("").returncode, 0)

    def test_pr_without_base_fails(self):
        self.assertNotEqual(self.resolve(EVENT_NAME="pull_request", PR_BASE_SHA="").returncode, 0)

    def test_branch_zero_before_falls_back_to_merge_base(self):
        sh(self.repo, "git", "checkout", "-qb", "feat2")
        with open(os.path.join(self.repo, MANIFEST), "w") as f:
            f.write("# truncated\n")
        self.commit("drop manifest line")
        r = self.resolve(EVENT_NAME="push", REF_NAME="feat2", PUSH_BEFORE=ZERO)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(r.stdout.strip(), self.main_sha)
        g = self.guard(r.stdout.strip())
        self.assertNotEqual(g.returncode, 0)
        self.assertIn("只能追加", g.stdout)

    def test_manifest_line_modified_fails(self):
        sh(self.repo, "git", "checkout", "-qb", "feat4")
        with open(os.path.join(self.repo, MANIFEST), "w") as f:
            f.write("f" * 64 + "  " + self.mig + "\n")
        self.commit("rewrite manifest line")
        r = self.resolve(EVENT_NAME="push", REF_NAME="feat4", PUSH_BEFORE=self.main_sha)
        g = self.guard(r.stdout.strip())
        self.assertNotEqual(g.returncode, 0)
        self.assertIn("只能追加", g.stdout)

    def test_no_base_emits_error_annotation(self):
        r = self.resolve(EVENT_NAME="push", REF_NAME="main", PUSH_BEFORE="")
        self.assertIn("::error::", r.stderr)
        self.assertIn("::error::", self.guard("").stdout)

    def test_pr_valid_base_passes(self):
        sh(self.repo, "git", "checkout", "-qb", "pr-ok")
        self.write("db/migration/V2__add.sql", "select 1;\n")
        self.commit("add V2")
        r = self.resolve(EVENT_NAME="pull_request", PR_BASE_SHA=self.main_sha)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(r.stdout.strip(), self.main_sha)
        self.assertEqual(self.guard(r.stdout.strip()).returncode, 0)

    def test_pr_manifest_edit_fails(self):
        sh(self.repo, "git", "checkout", "-qb", "pr-bad")
        with open(os.path.join(self.repo, MANIFEST), "w") as f:
            f.write("e" * 64 + "  " + self.mig + "\n")
        self.commit("edit manifest")
        r = self.resolve(EVENT_NAME="pull_request", PR_BASE_SHA=self.main_sha)
        self.assertEqual(r.returncode, 0, r.stderr)
        g = self.guard(r.stdout.strip())
        self.assertNotEqual(g.returncode, 0)
        self.assertIn("只能追加", g.stdout)

    def test_dispatch_uses_merge_base_and_passes_clean(self):
        sh(self.repo, "git", "checkout", "-qb", "feat3")
        self.write("db/migration/V2__add.sql", "select 1;\n")
        self.commit("add V2")
        r = self.resolve(EVENT_NAME="workflow_dispatch", REF_NAME="feat3")
        self.assertEqual(r.stdout.strip(), self.main_sha, r.stderr)
        self.assertEqual(self.guard(r.stdout.strip()).returncode, 0)

    def test_manifest_new_since_base_passes(self):
        """换发布线时清单是新文件：基线提交里没有它，只会出现新增行，不算删改。"""
        sh(self.repo, "git", "checkout", "-qb", "new-line")
        with open(os.path.join(self.repo, MANIFEST)) as f:
            lines = f.read()
        os.remove(os.path.join(self.repo, MANIFEST))
        self.commit("base without manifest")
        base = self.head()
        self.write(MANIFEST, lines)
        self.commit("add manifest")
        g = self.guard(base)
        self.assertEqual(g.returncode, 0, g.stdout + g.stderr)
        # 登记进新清单以后照样受保护
        self.write(self.mig, "create table t(id bigint);\n")
        self.commit("edit released")
        g = self.guard(base)
        self.assertNotEqual(g.returncode, 0)
        self.assertIn("已发布迁移被修改", g.stdout)

    def test_deleting_manifest_fails(self):
        sh(self.repo, "git", "checkout", "-qb", "no-manifest")
        os.remove(os.path.join(self.repo, MANIFEST))
        self.commit("delete manifest")
        self.assertNotEqual(self.guard(self.main_sha).returncode, 0)

    def test_release_tag_header_enforces_completeness_and_ci_presence(self):
        """清单声明 # release-tag 时：验证标签内迁移不漏登不篡改，且 CI 下缺标签直接失败。"""
        with open(os.path.join(self.repo, self.mig), "rb") as f:
            v1_sum = hashlib.sha256(f.read()).hexdigest()
        self.write("db/migration/V2__released.sql", "create table u(id int);\n")
        with open(os.path.join(self.repo, "db/migration/V2__released.sql"), "rb") as f:
            v2_sum = hashlib.sha256(f.read()).hexdigest()
        self.write(
            MANIFEST,
            f"# release-tag: v1.1.0\n{v1_sum}  {self.mig}\n{v2_sum}  db/migration/V2__released.sql\n",
        )
        self.commit("release v1.1.0")
        sh(self.repo, "git", "tag", "v1.1.0")
        tag_sha = self.head()

        # 完整登记且标签可达 -> 通过（含 CI=true）
        env = dict(os.environ, BASE_SHA=tag_sha, CI="true")
        ok = sh(self.repo, "scripts/check-released-migrations.sh", env=env, check=False)
        self.assertEqual(ok.returncode, 0, ok.stdout + ok.stderr)

        # CI=true 下声明了不存在的发布标签 -> 失败
        missing_env = dict(os.environ, BASE_SHA=tag_sha, CI="true", RELEASE_TAG="v9.9.9")
        missing = sh(self.repo, "scripts/check-released-migrations.sh", env=missing_env, check=False)
        self.assertNotEqual(missing.returncode, 0)
        self.assertIn("缺少可信发布标签", missing.stdout)

        # 标签内存在漏登文件 -> 失败
        self.write("db/migration/V3__missed.sql", "create table m(id int);\n")
        self.commit("unregistered V3")
        sh(self.repo, "git", "tag", "v1.2.0")
        missed_env = dict(os.environ, BASE_SHA=self.head(), RELEASE_TAG="v1.2.0")
        missed = sh(self.repo, "scripts/check-released-migrations.sh", env=missed_env, check=False)
        self.assertNotEqual(missed.returncode, 0)
        self.assertIn("漏登已发布迁移", missed.stdout)


class ReleasedManifestTest(unittest.TestCase):
    """发布线从空树开始也须校验有效条目，无需创建提交或远端。"""

    def test_initial_manifest(self):
        with tempfile.TemporaryDirectory() as repo:
            sh(repo, "git", "init", "-q")
            os.makedirs(os.path.join(repo, "scripts"))
            script = "scripts/check-released-migrations.sh"
            shutil.copy(os.path.join(ROOT, script), os.path.join(repo, script))
            os.makedirs(os.path.join(repo, "db", "migration"))
            path = "db/migration/V1__init.sql"
            with open(os.path.join(repo, path), "wb") as f:
                f.write(b"select 1;")
            line = hashlib.sha256(b"select 1;").hexdigest() + "  " + path
            for content, expected in [("", "清单为空"), ("# blank\n  \n", "清单为空"),
                                      ("bad entry", "无效"), (line, "OK (1 files)"),
                                      ("0" * 64 + "  " + path, "已发布迁移被修改")]:
                with self.subTest(content=content):
                    with open(os.path.join(repo, MANIFEST), "w") as f:
                        f.write(content)
                    result = sh(repo, script, env=dict(os.environ, BASE_SHA=EMPTY_TREE), check=False)
                    self.assertEqual(result.returncode == 0, content == line, result.stderr)
                    self.assertIn(expected, result.stdout)


if __name__ == "__main__":
    unittest.main()
