"""init-pw-check.py 与 init.Dockerfile 守卫：校验 {argon2} 与 {bcrypt} 初始口令比对逻辑及依赖钉定。"""
from __future__ import annotations

import importlib.util
import sys
import types
import unittest
from pathlib import Path
from unittest import mock

import bcrypt

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "docker/full/init-pw-check.py"
DOCKERFILE = ROOT / "docker/full/init.Dockerfile"


def load_module():
    spec = importlib.util.spec_from_file_location("init_pw_check", SCRIPT)
    mod = importlib.util.module_from_spec(spec)
    assert spec.loader is not None
    spec.loader.exec_module(mod)
    return mod


class InitPwCheckTest(unittest.TestCase):
    def test_dockerfile_installs_argon2_cffi_and_bcrypt(self):
        text = DOCKERFILE.read_text(encoding="utf-8")
        self.assertIn("py3-bcrypt=", text)
        self.assertIn("py3-argon2-cffi=21.3.0-r3", text)

    def test_bcrypt_match_mismatch_and_invalid(self):
        mod = load_module()
        self.assertTrue(hasattr(mod, "verify_password"), "init-pw-check.py 需暴露 verify_password(pw, stored_hash)")
        raw = bcrypt.hashpw(b"InitPass!123", bcrypt.gensalt(rounds=4)).decode("utf-8")
        self.assertEqual(mod.verify_password("InitPass!123", "{bcrypt}" + raw), 0)
        self.assertEqual(mod.verify_password("Changed!456", "{bcrypt}" + raw), 1)
        self.assertEqual(mod.verify_password("InitPass!123", raw), 0)
        self.assertEqual(mod.verify_password("InitPass!123", "{bcrypt}$2a$10$broken"), 2)

    def test_argon2_match_mismatch_and_invalid_with_cffi_21_exceptions(self):
        mod = load_module()
        # 构造与 Alpine 3.20 py3-argon2-cffi=21.3.0-r3 异常层级一致的模拟模块
        exc_mod = types.ModuleType("argon2.exceptions")

        class Argon2Error(Exception):
            pass

        class VerificationError(Argon2Error):
            pass

        class VerifyMismatchError(VerificationError):
            pass

        class InvalidHash(VerificationError):
            pass

        exc_mod.Argon2Error = Argon2Error
        exc_mod.VerificationError = VerificationError
        exc_mod.VerifyMismatchError = VerifyMismatchError
        exc_mod.InvalidHash = InvalidHash

        argon2_mod = types.ModuleType("argon2")

        class FakePasswordHasher:
            def verify(self, stored: str, pw: str) -> bool:
                if stored == "$argon2id$v=19$m=19456,t=2,p=1$c2FsdA$aGFzaA":
                    if pw == "InitPass!123":
                        return True
                    raise VerifyMismatchError("mismatch")
                raise InvalidHash("bad hash")

        argon2_mod.PasswordHasher = FakePasswordHasher
        argon2_mod.exceptions = exc_mod

        valid_hash = "{argon2}$argon2id$v=19$m=19456,t=2,p=1$c2FsdA$aGFzaA"
        bad_hash = "{argon2}$argon2id$v=19$broken"
        with mock.patch.dict(sys.modules, {"argon2": argon2_mod, "argon2.exceptions": exc_mod}):
            self.assertEqual(mod.verify_password("InitPass!123", valid_hash), 0)
            self.assertEqual(mod.verify_password("Changed!456", valid_hash), 1)
            self.assertEqual(mod.verify_password("InitPass!123", bad_hash), 2)
            self.assertEqual(mod.verify_password("InitPass!123", valid_hash[len("{argon2}"):]), 0)

    def test_unknown_prefix_and_empty_return_2(self):
        mod = load_module()
        self.assertEqual(mod.verify_password("pw", ""), 2)
        self.assertEqual(mod.verify_password("pw", "{sha256}deadbeef"), 2)
        self.assertEqual(mod.verify_password("pw", "plaintext"), 2)


if __name__ == "__main__":
    unittest.main()
