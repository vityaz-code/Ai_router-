import os
import subprocess
import sys
import time

from conftest import ROOT


def test_only_expired_entries_are_removed(tmp_path):
    outside = tmp_path / "outside"
    outside.write_text("x")
    root = tmp_path / "tmp"
    (root / "old_dir").mkdir(parents=True)
    (root / "mixed").mkdir()
    for name in ("old", "fresh", "old_dir/file", "mixed/fresh"):
        (root / name).write_text("x")
    (root / "link").symlink_to(outside)
    past = time.time() - 2 * 86400
    for name in ("old", "old_dir/file", "old_dir", "mixed", "link"):
        os.utime(root / name, (past, past), follow_symlinks=False)

    env = {"TARGET_DIR": str(root), "TTL_SECONDS": "86400"}
    command = [sys.executable, str(ROOT / "cleaner" / "ttl_cleaner.py"), "--once"]
    assert subprocess.run(command, env=env).returncode == 0
    left = {str(p.relative_to(root)) for p in root.rglob("*")}
    assert left == {"fresh", "mixed", "mixed/fresh"}
    assert outside.exists()
