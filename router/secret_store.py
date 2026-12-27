"""Секреты, введённые из приложения: один файл 0600 в STATE_DIR своего отдела."""

import contextlib
import json
import os
from datetime import UTC, datetime
from pathlib import Path
from typing import Any


def write_private(path: Path, data: Any) -> None:
    """Атомарно: сбой посреди записи оставляет прежний файл."""
    temporary = path.with_suffix(".tmp")
    # Права 0600 действуют только на новый файл, поэтому остаток прошлого сбоя убираем.
    temporary.unlink(missing_ok=True)
    try:
        fd = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as file:
            json.dump(data, file)
            file.flush()
            os.fsync(file.fileno())
        temporary.replace(path)
    finally:
        with contextlib.suppress(OSError):
            temporary.unlink()


class SecretStore:
    """{раздел: {"values": ..., "updated_at": ...}}. Запись заменяет раздел целиком."""

    def __init__(self, directory: Path):
        self.path = directory / "connections.json"
        try:
            self._data = json.loads(self.path.read_text(encoding="utf-8"))
        except FileNotFoundError:
            self._data = {}
        except ValueError:
            raise RuntimeError(f"{self.path} is not valid JSON") from None

    def values(self, section: str) -> dict[str, Any] | None:
        entry = self._data.get(section)
        return entry and entry["values"]

    def updated_at(self, section: str) -> str | None:
        entry = self._data.get(section)
        return entry and entry["updated_at"]

    def save(self, section: str, values: dict[str, Any]) -> None:
        now = datetime.now(UTC).isoformat(timespec="seconds")
        data = self._data | {section: {"values": values, "updated_at": now}}
        write_private(self.path, data)
        self._data = data
