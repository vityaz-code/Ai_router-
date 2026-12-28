"""Состояние одного router: расход квоты и cooldown аккаунтов (SQLite), резервы (память).

В базе только числа, статусы и отпечатки аккаунтов: ни текстов запросов, ни ключей.
Резервы живут в памяти, поэтому перезапуск не оставляет зависших резервов.
"""

import sqlite3
import time
import uuid
from dataclasses import dataclass
from datetime import UTC, datetime
from pathlib import Path

UNCLAIMED_RESERVATION_SECONDS = 30


def today() -> str:
    return datetime.now(UTC).strftime("%Y-%m-%d")


@dataclass
class Reservation:
    amount: int
    allowed: bool  # хватает ли квоты на основной запрос
    fact_check_allowed: bool  # и ещё на проверку ответа
    track: str | None = None  # под-лимит внутри доли отдела, например "languages"
    track_exhausted: bool = False  # не хватило именно под-лимита


class State:
    def __init__(self, directory: Path):
        self.db = sqlite3.connect(directory / "router.sqlite3", autocommit=True)
        self.db.execute("PRAGMA temp_store = MEMORY")
        self.db.execute(
            "CREATE TABLE IF NOT EXISTS usage (day TEXT, provider TEXT, tokens INTEGER NOT NULL,"
            " calls INTEGER NOT NULL, PRIMARY KEY (day, provider))"
        )
        self.db.execute(
            "CREATE TABLE IF NOT EXISTS cooldowns (account TEXT, model TEXT, until REAL NOT NULL,"
            " reason TEXT NOT NULL, PRIMARY KEY (account, model))"
        )
        self.db.execute(
            "CREATE TABLE IF NOT EXISTS checks (account TEXT PRIMARY KEY, status TEXT NOT NULL,"
            " detail TEXT, checked_at REAL NOT NULL)"
        )
        self.db.execute(
            "CREATE TABLE IF NOT EXISTS track_usage (day TEXT, track TEXT, tokens INTEGER NOT NULL,"
            " PRIMARY KEY (day, track))"
        )
        self._active: dict[int, Reservation] = {}
        self._unclaimed: dict[str, tuple[float, Reservation]] = {}

    def close(self) -> None:
        self.db.close()

    # --- квота ---

    def used(self) -> int:
        query = "SELECT COALESCE(SUM(tokens), 0) FROM usage WHERE day = ?"
        return self.db.execute(query, (today(),)).fetchone()[0]

    def used_by_provider(self) -> dict[str, int]:
        query = "SELECT provider, tokens FROM usage WHERE day = ? ORDER BY provider"
        return dict(self.db.execute(query, (today(),)).fetchall())

    def track_used(self, track: str) -> int:
        query = "SELECT COALESCE(SUM(tokens), 0) FROM track_usage WHERE day = ? AND track = ?"
        return self.db.execute(query, (today(), track)).fetchone()[0]

    def reserved(self, track: str | None = None) -> int:
        self._drop_stale()
        return sum(r.amount for r in self._active.values() if track in (None, r.track))

    def reserve(
        self,
        cost: int,
        fact_check_cost: int,
        ceiling: int,
        track: str | None = None,
        track_ceiling: int = 0,
    ) -> Reservation:
        """Резервирует основной запрос вместе с проверкой, а если не хватает - без неё.

        С track запрос должен уложиться и в долю отдела, и в свой под-лимит.
        """
        free = ceiling - self.used() - self.reserved()
        track_exhausted = False
        if track:
            track_free = track_ceiling - self.track_used(track) - self.reserved(track)
            track_exhausted = track_free < cost <= free
            free = min(free, track_free)
        fact_check_allowed = cost + fact_check_cost <= free
        allowed = cost <= free
        amount = cost + fact_check_cost if fact_check_allowed else cost if allowed else 0
        reservation = Reservation(amount, allowed, fact_check_allowed, track, track_exhausted)
        self._active[id(reservation)] = reservation
        return reservation

    def record(self, reservation: Reservation, provider: str, tokens: int) -> None:
        self.db.execute(
            "INSERT INTO usage VALUES (?, ?, ?, 1) ON CONFLICT (day, provider)"
            " DO UPDATE SET tokens = tokens + excluded.tokens, calls = calls + 1",
            (today(), provider, tokens),
        )
        if reservation.track:
            self.db.execute(
                "INSERT INTO track_usage VALUES (?, ?, ?) ON CONFLICT (day, track)"
                " DO UPDATE SET tokens = tokens + excluded.tokens",
                (today(), reservation.track, tokens),
            )
        reservation.amount = max(0, reservation.amount - tokens)

    def release(self, reservation: Reservation) -> None:
        self._active.pop(id(reservation), None)

    # Двухшаговый резерв для burst: gateway сначала резервирует, потом шлёт запрос с id.

    def park(self, reservation: Reservation) -> str:
        reservation_id = uuid.uuid4().hex
        self._unclaimed[reservation_id] = (time.monotonic(), reservation)
        return reservation_id

    def claim(self, reservation_id: str) -> Reservation | None:
        self._drop_stale()
        entry = self._unclaimed.pop(reservation_id, None)
        return entry[1] if entry else None

    def _drop_stale(self) -> None:
        deadline = time.monotonic() - UNCLAIMED_RESERVATION_SECONDS
        for key, (created, reservation) in list(self._unclaimed.items()):
            if created < deadline:
                del self._unclaimed[key]
                self.release(reservation)

    # --- cooldown аккаунтов ---

    def set_cooldown(self, account: str, model: str, seconds: float, reason: str) -> None:
        self.db.execute(
            "INSERT OR REPLACE INTO cooldowns VALUES (?, ?, ?, ?)",
            (account, model, time.time() + seconds, reason),
        )

    def cooldown_left(self, account: str, model: str) -> float:
        query = "SELECT until FROM cooldowns WHERE account = ? AND model = ?"
        row = self.db.execute(query, (account, model)).fetchone()
        return max(0.0, row[0] - time.time()) if row else 0.0

    def cooldown_reason(self, account: str) -> str | None:
        """Почему аккаунт сейчас отдыхает хотя бы для одной модели; отказ ключа важнее лимита."""
        query = "SELECT MIN(reason) FROM cooldowns WHERE account = ? AND until > ?"
        return self.db.execute(query, (account, time.time())).fetchone()[0]

    def clear_rejection(self, account: str) -> None:
        """Проверка прошла: ждать конца паузы после отказа ключа незачем."""
        self.db.execute(
            "DELETE FROM cooldowns WHERE account = ? AND reason = 'account'", (account,)
        )

    # --- последняя проверка подключения из приложения ---

    def set_check(self, account: str, status: str, detail: str | None) -> None:
        self.db.execute(
            "INSERT OR REPLACE INTO checks VALUES (?, ?, ?, ?)",
            (account, status, detail, time.time()),
        )

    def last_check(self, account: str) -> tuple[str, str | None, float] | None:
        """(статус, подробность, время)."""
        query = "SELECT status, detail, checked_at FROM checks WHERE account = ?"
        return self.db.execute(query, (account,)).fetchone()
