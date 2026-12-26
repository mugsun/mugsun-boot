"""init show 用：管理员当前口令哈希是否仍是初始口令。
读环境变量 INIT_PW（明文初始口令）与 HASH（sys_user.password，支持 {argon2} 与 {bcrypt}）。
退出码：0 = 仍是初始口令；1 = 已改过；2 = 哈希格式不认识（无法判断）。"""
import os
import sys


def verify_password(pw: str, stored_hash: str) -> int:
    h = (stored_hash or "").strip()
    if not h:
        return 2
    if h.startswith("{argon2}"):
        return _verify_argon2(pw, h[len("{argon2}"):])
    if h.startswith(("$argon2id$", "$argon2i$", "$argon2d$")):
        return _verify_argon2(pw, h)
    if h.startswith("{bcrypt}"):
        return _verify_bcrypt(pw, h[len("{bcrypt}"):])
    if h.startswith("{"):
        return 2  # 其它 DelegatingPasswordEncoder 前缀：不认识
    if h.startswith(("$2a$", "$2b$", "$2y$")):
        return _verify_bcrypt(pw, h)
    return 2


def _verify_argon2(pw: str, raw_hash: str) -> int:
    if not raw_hash.startswith(("$argon2id$", "$argon2i$", "$argon2d$")):
        return 2
    try:
        from argon2 import PasswordHasher
        from argon2.exceptions import Argon2Error, InvalidHash, VerificationError, VerifyMismatchError
    except ImportError:
        return 2
    try:
        PasswordHasher().verify(raw_hash, pw)
        return 0
    except VerifyMismatchError:
        return 1
    except (InvalidHash, VerificationError, Argon2Error, ValueError):
        return 2


def _verify_bcrypt(pw: str, raw_hash: str) -> int:
    if not raw_hash.startswith(("$2a$", "$2b$", "$2y$")):
        return 2
    try:
        import bcrypt
    except ImportError:
        return 2
    try:
        return 0 if bcrypt.checkpw(pw.encode("utf-8"), raw_hash.encode("utf-8")) else 1
    except ValueError:
        return 2


if __name__ == "__main__":
    sys.exit(verify_password(os.environ.get("INIT_PW", ""), os.environ.get("HASH", "")))
