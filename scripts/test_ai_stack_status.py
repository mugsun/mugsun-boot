"""Offline CLI contracts for ai-stack-status.sh. No project tools or services required."""

import itertools
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


SCRIPT = Path(__file__).with_name("ai-stack-status.sh").resolve()
BASH = shutil.which("bash")
REPOS = ("mugsun-boot", "mugsun-pc", "mugsun-app", "mugsun-cloud", "mugsun-skills")
PORTS = {"postgres": 5432, "redis": 6379, "boot": 8080, "pc": 3006}
COMPOSE = "docker compose up -d --wait"
BUILD = "./mvnw -pl mugsun-boot-server -am package -DskipTests"
START = "java -jar mugsun-boot-server/target/mugsun-boot.jar --spring.profiles.active=dev"
PC = "(cd ../mugsun-pc && pnpm install && pnpm dev)"
DB_ENV = ["MUGSUN_DB_PASSWORD", "MUGSUN_REDIS_PASSWORD"]


class StackStatusTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.base = Path(tmp.name) / "workspace with spaces"
        self.root = self.base / "mugsun-boot"
        self.script = self.root / "scripts" / SCRIPT.name
        self.script.parent.mkdir(parents=True)
        shutil.copy2(SCRIPT, self.script)
        (self.root / "pom.xml").touch()
        (self.base / "mugsun-pc").mkdir()
        self.bin = self.base / "bin"
        self.bin.mkdir()
        # Isolate system tools and injected shell options. Only java -version may run.
        self.env = {"PATH": str(self.bin), "HOME": str(self.base)}
        for tool in ("javac", "mvn", "node", "pnpm", "docker", "curl", "nc"):
            self.stub(tool, ': > "$HOME/unexpected"')
        self.stub("java", """[ "$#" = 1 ] && [ "$1" = -version ] || : > unexpected
echo 'notice tok-a' >&2
echo 'openjdk version "25.0.1" tok-a' >&2""")

    def stub(self, tool, body):
        binary = self.bin / tool
        binary.write_text("#!/bin/sh\n" + body + "\n", encoding="utf-8")
        binary.chmod(0o755)

    def cli(self, *args, code=0):
        proc = subprocess.run(
            [BASH, "-u", str(self.script), *args], cwd=self.base, env=self.env,
            capture_output=True, text=True, timeout=5,
        )
        self.assertEqual(proc.returncode, code, proc.stderr)
        self.assertFalse((self.base / "unexpected").exists())
        self.assertNotIn("tok-a", proc.stdout + proc.stderr)
        if code:
            self.assertFalse(proc.stdout)
            self.assertEqual(proc.stderr, "Invalid arguments. See scripts/ai-stack-status.sh --help.\n")
        else:
            self.assertFalse(proc.stderr)
        return proc.stdout

    def report(self, up="", *args):
        flags = ["--mock-up", up] if up else []
        return json.loads(self.cli("--json", *flags, "--offline-check", *args))

    def test_help_and_human_summary(self):
        help_text = self.cli("--help")
        for option in ("--json", "--timeout", "--offline-check", "--mock-up"):
            self.assertIn(option, help_text)
        self.assertEqual(help_text, self.cli("-h"))
        human = self.cli("--offline-check")
        for value in ("offline", "java", "25", "mugsun-pc", "/actuator/health", BUILD, PC):
            self.assertIn(value, human)

    def test_all_down_and_deterministic_json(self):
        data = self.report("", "--timeout", "1")
        self.assertTrue(data["offline"])
        self.assertFalse(data["ready"])
        self.assertEqual(data, self.report("", "--timeout", "1"))
        self.assertEqual(data["requiredEnv"], ["MUGSUN_POSTGRES_SUPER_PASSWORD", *DB_ENV])
        self.assertEqual(data["nextCommands"], [COMPOSE, BUILD, START, PC])
        for name, port in PORTS.items():
            self.assertEqual(data["services"][name]["port"], port)
            self.assertFalse(data["services"][name]["listening"])
        self.assertEqual(data["services"]["boot"]["healthPath"], "/actuator/health")
        self.assertFalse(data["services"]["boot"]["healthy"])
        for command in data["nextCommands"]:
            subprocess.run([BASH, "-n", "-c", command], check=True)

    def test_db_only(self):
        data = self.report("postgres,redis")
        self.assertEqual(data["nextCommands"], [BUILD, START, PC])
        self.assertEqual(data["requiredEnv"], DB_ENV)
        self.assertTrue(data["services"]["postgres"]["listening"])
        self.assertTrue(data["services"]["redis"]["listening"])

    def test_only_start_missing_dependency(self):
        for present, missing in (("redis", "postgres"), ("postgres", "redis")):
            with self.subTest(present=present):
                data = self.report(present + ",boot,pc")
                self.assertEqual(data["nextCommands"], [COMPOSE + " " + missing])
                self.assertFalse(data["ready"])

    def test_boot_up_pc_down(self):
        data = self.report("postgres,redis,boot")
        self.assertEqual(data["nextCommands"], [PC])
        self.assertEqual(data["requiredEnv"], [])
        self.assertTrue(data["services"]["boot"]["healthy"])
        self.assertFalse(data["services"]["pc"]["listening"])

    def test_all_up(self):
        data = self.report("postgres,redis,boot,pc")
        self.assertTrue(data["ready"])
        self.assertEqual(data["nextCommands"], [])
        self.assertEqual(data["requiredEnv"], [])
        self.assertTrue(all(s["listening"] for s in data["services"].values()))
        human = self.cli("--offline-check", "--mock-up", "postgres,redis,boot,pc")
        self.assertNotIn("Next commands", human)
        self.assertNotIn("Export first", human)

    def test_partial_states_with_app_checkout(self):
        (self.base / "mugsun-app").mkdir()
        for pg, redis, boot, pc in itertools.product(
            (False, True), (False, True), ("", "boot", "boot-open"), (False, True),
        ):
            up = ",".join(filter(None, ("postgres" if pg else "", "redis" if redis else "",
                                        boot, "pc" if pc else "")))
            with self.subTest(up=up):
                data = self.report(up)
                self.assertTrue(data["repos"]["mugsun-app"])
                self.assertEqual(data["ready"], pg and redis and boot == "boot" and pc)
                expected = []
                if not (pg and redis):
                    expected.append(COMPOSE + (" redis" if pg else " postgres" if redis else ""))
                if not boot:
                    expected.extend([BUILD, START])
                elif boot == "boot-open":
                    expected.append("scripts/ai-stack-status.sh --json")
                if not pc:
                    expected.append(PC)
                self.assertEqual(data["nextCommands"], expected)

    def test_open_unhealthy_boot_does_not_start_a_second_instance(self):
        data = self.report("postgres,redis,boot-open,pc")
        self.assertFalse(data["ready"])
        self.assertTrue(data["services"]["boot"]["listening"])
        self.assertFalse(data["services"]["boot"]["healthy"])
        self.assertNotIn(START, data["nextCommands"])

    def test_actuator_aggregate_status_from_stdin(self):
        # Exercise the live HTTP parser with a pipe, without binding a port.
        for status, body, healthy in (
            (200, '{"status":"UP"}', True),
            (200, '{ "groups": ["liveness","readiness"],\n "status" : "UP" }', True),
            (200, '{"status":"UP","groups":["readiness"]}', True),
            (503, '{"status":"UP"}', False),
            (302, '{"status":"UP"}', False),
            (200, '{"status":"DOWN","components":{"db":{"status":"UP"}}}', False),
            (200, '{"components":{"db":{"status":"UP"}}}', False),
            (200, '{"status":"UP",', False),
            (200, '<html>tok-a</html>', False),
            (200, '', False),
        ):
            with self.subTest(status=status, body=body):
                proc = subprocess.run(
                    [BASH, "-c", 'source "$1"; timeout=1; actuator_up', "bash", str(self.script)],
                    env=self.env, capture_output=True, timeout=3,
                    input=f"HTTP/1.1 {status} test\r\nX-Test: tok-a\r\n\r\n{body}".encode(),
                )
                self.assertEqual(proc.returncode, 0 if healthy else 1)
                self.assertEqual(proc.stdout + proc.stderr, b"")

    def test_offline_never_calls_socket_probe(self):
        proc = subprocess.run(
            [BASH, "-c", """source "$1"
socket_probe() { : > "$HOME/unexpected"; }
main --offline-check --json""", "bash", str(self.script)],
            env=self.env, capture_output=True, timeout=3, check=True,
        )
        self.assertTrue(json.loads(proc.stdout)["offline"])
        self.assertFalse((self.base / "unexpected").exists())

    def test_siblings_are_relative_to_script_and_missing_checkout_is_handled(self):
        (self.base / "mugsun-pc").rmdir()
        (self.base / "mugsun-skills").mkdir()
        data = self.report("postgres,redis,boot")
        self.assertEqual(data["repos"], {r: r in (REPOS[0], REPOS[-1]) for r in REPOS})
        self.assertEqual(data["nextCommands"], [
            "git clone https://github.com/mugsun/mugsun-pc.git ../mugsun-pc", PC,
        ])

    def test_weird_workspace_and_java_diagnostics_never_enter_json(self):
        baseline = self.report()
        new_base = self.base.with_name('tok-a "quoted"\\dir\t[1]\n')
        self.base.rename(new_base)
        self.base = new_base
        self.script = new_base / "mugsun-boot" / "scripts" / SCRIPT.name
        self.bin = new_base / "bin"
        self.env.update(PATH=str(self.bin), HOME=str(new_base), CDPATH="tok-a")
        self.stub("java", r"""printf 'tok-a\t"\\\001\nopenjdk version "25.0.1" \\"tok-a\033\n' >&2""")
        raw = self.cli("--json", "--offline-check")
        self.assertEqual(len(raw.splitlines()), 1)
        self.assertEqual(json.loads(raw), baseline)
        self.assertNotIn("quoted", self.cli("--offline-check"))

    def test_symlink_chain_resolves_checkout_not_launcher_directory(self):
        (self.base / "mugsun-app").mkdir()
        expected = self.report("postgres,redis,boot")
        launchers = self.base / "outside" / "bin"
        launchers.mkdir(parents=True)
        relative = launchers / 'link "a"\\b\t'
        relative.symlink_to(Path("../../mugsun-boot/scripts") / SCRIPT.name)
        absolute = self.base / "tok-a"
        absolute.symlink_to(relative)
        for link in (relative, absolute):
            with self.subTest(link=link.name):
                self.script = link.relative_to(self.base)
                self.assertEqual(self.report("postgres,redis,boot"), expected)

    def test_java_subprocess_does_not_inherit_credentials(self):
        keys = (*DB_ENV, "MUGSUN_POSTGRES_SUPER_PASSWORD", "MUGSUN_DB_URL",
                "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "EXTRA_PRIVATE")
        self.env.update(dict.fromkeys(keys, "tok-a"))
        checks = "\n".join('test -z "$' + key + '" || : > unexpected' for key in keys)
        self.stub("java", checks + """\necho 'java version "25"' >&2""")
        self.assertEqual(self.report()["tools"]["java"]["major"], 25)

    def test_slow_java_launcher_cannot_hold_output_open(self):
        self.stub("java", "exec /bin/sleep 4")
        proc = subprocess.run(
            [BASH, "-u", str(self.script), "--offline-check", "--json", "--timeout", "1"],
            cwd=self.base, env=self.env, capture_output=True, check=True, timeout=3,
        )
        self.assertFalse(proc.stderr)
        self.assertIsNone(json.loads(proc.stdout)["tools"]["java"]["major"])

    def test_unterminated_and_oversized_java_output(self):
        self.stub("java", """printf 'java version "25"' >&2""")
        self.assertEqual(self.report()["tools"]["java"]["major"], 25)
        self.stub("java", r"""printf '%09000d\njava version "25" tok-a\n' 0 >&2""")
        self.assertIsNone(self.report()["tools"]["java"]["major"])

    def test_tools_and_java_minimum(self):
        tools = self.report()["tools"]
        self.assertEqual(tools["java"], {"installed": True, "major": 25, "meetsMinimum": True})
        for name in ("javac", "mvn", "node", "pnpm", "docker"):
            self.assertTrue(tools[name])
        for version, major in (("24.0.2", 24), ("26-ea", 26), ("1.8.0", 8), ("tok-a", None)):
            with self.subTest(version=version):
                self.stub("java", f"""echo 'java version "{version}"' >&2""")
                java = self.report()["tools"]["java"]
                self.assertEqual(java["major"], major)
                self.assertEqual(java["meetsMinimum"], major is not None and major >= 25)
        for tool in self.bin.iterdir():
            tool.unlink()
        tools = self.report()["tools"]
        self.assertFalse(tools["java"]["installed"])
        self.assertIsNone(tools["java"]["major"])
        self.assertFalse(any(tools[name] for name in ("mvn", "node", "pnpm", "docker")))

    def test_redaction_and_numeric_port_overrides(self):
        self.env.update({key: "tok-a" for key in (
            *DB_ENV, "MUGSUN_POSTGRES_SUPER_PASSWORD", "MUGSUN_DB_URL", "JAVA_TOOL_OPTIONS",
        )})
        self.env.update(MUGSUN_DB_PORT="15432", MUGSUN_REDIS_PORT="16379")
        data = self.report()
        self.assertEqual(data["services"]["postgres"]["port"], 15432)
        self.assertEqual(data["services"]["redis"]["port"], 16379)
        self.cli("--offline-check")
        self.env.update(MUGSUN_DB_PORT="tok-a", MUGSUN_REDIS_PORT="65536")
        data = self.report()
        self.assertEqual(data["services"]["postgres"]["port"], 5432)
        self.assertEqual(data["services"]["redis"]["port"], 6379)

    def test_invalid_args(self):
        for args in (("--tok-a",), ("--timeout",), ("--timeout", "0"),
                     ("--timeout", "-1"), ("--timeout", "61"), ("--timeout", "tok-a"),
                     ("--mock-up", "boot"), ("--offline-check", "--mock-up"),
                     ("--mock-up", "tok-a", "--offline-check"),
                     ("--offline-check", "--mock-up", "boot,,pc"),
                     ("--offline-check", "--mock-up", "boot,boot-open")):
            with self.subTest(args=args):
                self.cli("--json", *args, code=2)

    def test_timeout_bounds_and_non_decimal_values(self):
        for value in ("", " 1", "1 ", "01", "+1", "1.0", "1e1", "1\n", "0x2", "1+1",
                      "1;tok-a", "9" * 128, "--help"):
            with self.subTest(value=value):
                self.cli("--offline-check", "--timeout", value, code=2)
        for value in (1, 9, 10, 59, 60):
            self.assertEqual(self.report("", "--timeout", str(value))["timeout"], value)

    def test_unknown_flags_do_not_echo_input(self):
        for flag in ("--json=true", "--timeout=2", "-v", "--", "--tok-a\n", '"\\tok-a'):
            with self.subTest(flag=flag):
                self.cli("--offline-check", flag, code=2)
                self.cli("--help", flag, code=2)


if __name__ == "__main__":
    unittest.main()
