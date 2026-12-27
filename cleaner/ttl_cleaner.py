"""Удаляет из TARGET_DIR файлы и директории старше TTL_SECONDS (по mtime).

Режимы: без аргументов - цикл с паузой CLEAN_INTERVAL_SECONDS; --once - один проход.
Симлинки не разыменовываются: удаляется сама ссылка, а не её цель.
"""

import logging
import os
import signal
import sys
import threading
import time
from pathlib import Path

log = logging.getLogger("ttl_cleaner")


def positive_int(name: str, default: int) -> int:
    value = int(os.environ.get(name) or default)
    if value <= 0:
        raise SystemExit(f"{name} must be > 0, got {value}")
    return value


def clean(root: Path, ttl: int) -> tuple[int, int]:
    """Возвращает (удалено, ошибок). Сам root не удаляется."""
    cutoff = time.time() - ttl
    removed = errors = 0

    def remove(entry: os.DirEntry, is_dir: bool) -> bool:
        nonlocal removed, errors
        try:
            # rmdir, а не rmtree: если внутри успел появиться файл, он уцелеет.
            os.rmdir(entry.path) if is_dir else os.unlink(entry.path)
        except FileNotFoundError:
            return True
        except OSError as exc:
            errors += 1
            log.error("cannot remove %r: %s", entry.path, exc)
            return False
        removed += 1
        log.info("removed %s %r", "dir" if is_dir else "file", entry.path)
        return True

    def walk(directory: str) -> bool:
        """Чистит directory и сообщает, осталась ли она пустой."""
        nonlocal errors
        try:
            with os.scandir(directory) as it:
                entries = list(it)
        except FileNotFoundError:
            return False
        except OSError as exc:
            errors += 1
            log.error("cannot read %r: %s", directory, exc)
            return False

        empty = True
        for entry in entries:
            try:
                # mtime берём до обхода: удаление содержимого обновит его у директории.
                expired = entry.stat(follow_symlinks=False).st_mtime < cutoff
                is_dir = entry.is_dir(follow_symlinks=False)
            except FileNotFoundError:
                continue
            removable = walk(entry.path) if is_dir else True
            if not (removable and expired and remove(entry, is_dir)):
                empty = False
        return empty

    walk(str(root))
    return removed, errors


def main() -> int:
    logging.basicConfig(
        level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s", stream=sys.stdout
    )
    root = Path(os.environ.get("TARGET_DIR", "/daily_tmp")).resolve()
    ttl = positive_int("TTL_SECONDS", 86400)
    interval = positive_int("CLEAN_INTERVAL_SECONDS", 300)
    if root == Path("/") or not root.is_dir():
        raise SystemExit(f"TARGET_DIR is not a usable directory: {root}")

    once = "--once" in sys.argv[1:]
    stop = threading.Event()
    for sig in (signal.SIGTERM, signal.SIGINT):
        signal.signal(sig, lambda *_: stop.set())

    log.info("start target=%s ttl=%ss once=%s", root, ttl, once)
    while not stop.is_set():
        removed, errors = clean(root, ttl)
        log.info("pass done removed=%d errors=%d", removed, errors)
        if once:
            return 1 if errors else 0
        stop.wait(interval)
    log.info("stopped")
    return 0


if __name__ == "__main__":
    sys.exit(main())
