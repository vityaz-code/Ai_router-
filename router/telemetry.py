"""Телеметрия обучения: чистые формулы и журнал попыток.

Здесь нет ни моделей, ни случайности: одинаковая история даёт одинаковое решение. Модель только
ставит оценку и называет тип ошибки, всё остальное считает этот файл. Время приходит параметром.
Обычная учёба и языки ведут два разных журнала и друг о друге не знают.
"""

import json
import os
import uuid
from collections.abc import Iterable
from dataclasses import asdict, dataclass
from datetime import UTC, date, datetime, timedelta
from pathlib import Path
from statistics import fmean, median
from typing import Any
from zoneinfo import ZoneInfo

from diaries import DiaryDamaged

ALPHA = 0.5  # мастерство: new = old + ALPHA * (score - old)
HINT_FACTOR = 0.8  # с подсказкой оценка стоит меньше, и закрыть тему на одних подсказках нельзя
UNVERIFIED_CAP = 0.84  # чуть ниже порога закрытия: без проверки Gemini его не достичь

MIN_TIER, START_TIER, MAX_TIER = 1, 2, 5
PROMOTE, DEMOTE = 0.85, 0.5  # качество ответа, при котором сложность растёт и падает
WINS_TO_PROMOTE = 2

TAG_DECAY = 0.8  # старые ошибки забываются с каждым проверенным ответом
TAG_FLOOR = 0.1
FREQUENT_TAG = 0.5
LATENCY_ALPHA = 0.3

WEIGHT_STEP = 0.5
WEIGHT_MIN, WEIGHT_MAX = 0.25, 3.0
RECENT_FORMATS = 4  # недавно использованный формат уступает очередь остальным
DRILL = "drill"

BREAK = timedelta(minutes=20)  # такая пауза заканчивает занятие
MAX_SESSION_MINUTES = 90
FATIGUE_WINDOW = 3  # последние ответы сравниваются с остальными в том же занятии
TIRED, REST = 0.35, 0.7

MAX_ATTEMPTS = 200


def now() -> datetime:
    return datetime.now(UTC)


def clamp(value: float, low: float, high: float) -> float:
    return min(max(value, low), high)


def write_json(path: Path, data: Any) -> None:
    temporary = path.with_name(f".{uuid.uuid4().hex}.tmp")
    temporary.write_text(json.dumps(data, ensure_ascii=False, indent=1), encoding="utf-8")
    os.replace(temporary, path)


def read_json(path: Path, what: str) -> dict[str, Any]:
    """Повреждённый файл - ошибка, а не пустая история: иначе следующая запись её стёрла бы."""
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except FileNotFoundError:
        return {}
    except ValueError:
        raise DiaryDamaged(f"{what} is not valid JSON") from None


# --- мастерство ---


def ema(old: float | None, score: float, verified: bool = True, hint: bool = False) -> float:
    """Первая оценка берётся как есть, дальше - скользящее среднее."""
    score = score * HINT_FACTOR if hint else score
    new = score if old is None else old + ALPHA * (score - old)
    if not verified:
        new = min(new, max(old or 0.0, UNVERIFIED_CAP))
    return round(new, 3)


# --- состояние одной темы ---


def new_engine() -> dict[str, Any]:
    return {
        "tier": START_TIER,
        "wins": 0,
        "attempts": 0,
        "hints": 0,
        "latency_ms": None,
        "error_tags": {},
        "boss_at": None,
    }


def advance(
    engine: dict[str, Any],
    quality: float,
    verified: bool,
    hint: bool = False,
    latency_ms: int | None = None,
    tag: str | None = None,
) -> dict[str, Any]:
    """Состояние после ответа. Непроверенный ответ не двигает ни сложность, ни типы ошибок."""
    result = new_engine() | engine
    result["attempts"] += 1
    result["hints"] += hint
    if latency_ms is not None:
        old = result["latency_ms"]
        change = 0 if old is None else LATENCY_ALPHA * (latency_ms - old)
        result["latency_ms"] = round(latency_ms if old is None else old + change)
    if not verified:
        return result
    if quality < DEMOTE:
        result["tier"], result["wins"] = max(MIN_TIER, result["tier"] - 1), 0
    elif quality >= PROMOTE and not hint:
        result["wins"] += 1
        if result["wins"] >= WINS_TO_PROMOTE:
            result["tier"], result["wins"] = min(MAX_TIER, result["tier"] + 1), 0
    else:
        result["wins"] = 0
    tags = {name: weight * TAG_DECAY for name, weight in result["error_tags"].items()}
    if tag:
        tags[tag] = tags.get(tag, 0) + 1
    result["error_tags"] = {n: round(w, 3) for n, w in tags.items() if w >= TAG_FLOOR}
    return result


def ranked_tags(engine: dict[str, Any]) -> list[str]:
    return sorted(engine["error_tags"], key=lambda name: (-engine["error_tags"][name], name))


def frequent_tag(engine: dict[str, Any]) -> str | None:
    tags = ranked_tags(engine)
    return tags[0] if tags and engine["error_tags"][tags[0]] >= FREQUENT_TAG else None


def tag_to_plant(engine: dict[str, Any], known: Iterable[str]) -> str:
    """Тип ошибки для Flaw Hunt: по кругу из трёх самых частых, чтобы ответ не угадывался."""
    ranked = ranked_tags(engine)
    candidates = [*ranked, *(name for name in known if name not in ranked)][:3]
    return candidates[engine["attempts"] % len(candidates)]


def public_engine(engine: dict[str, Any]) -> dict[str, Any]:
    shown = ("tier", "attempts", "hints", "latency_ms")
    tags = {name: engine["error_tags"][name] for name in ranked_tags(engine)}
    return {name: engine[name] for name in shown} | {"error_tags": tags}


def answer_time(reported_ms: int | None, created: str, at: datetime) -> int | None:
    """Время от клиента, но не больше прошедшего на сервере. Не прислал - неизвестно."""
    if reported_ms is None:
        return None
    passed = (at - datetime.fromisoformat(created)).total_seconds() * 1000
    return int(clamp(reported_ms, 0, max(0.0, passed)))


# --- форматы ---


def next_weight(weight: float, quality: float, expected: float) -> float:
    """Формат, после которого ответ лучше прежнего уровня, получает больший вес."""
    return round(clamp(weight + WEIGHT_STEP * (quality - expected), WEIGHT_MIN, WEIGHT_MAX), 3)


def pick_format(
    formats: list[str], weights: dict[str, float], recent: list[str], tired: bool = False
) -> str:
    """Наибольшее weight / (1 + сколько раз был недавно); при равенстве - тот, что был давнее."""
    if tired and DRILL in formats:
        return DRILL
    last = recent[-RECENT_FORMATS:]

    def order(name: str) -> tuple[float, int]:
        ago = last[::-1].index(name) if name in last else len(last)
        return weights.get(name, 1.0) / (1 + last.count(name)), ago

    return max(formats, key=order)


# --- серия дней ---


def next_streak(streak: dict[str, Any], today: date) -> dict[str, Any]:
    if streak.get("last") == today.isoformat():
        return streak
    days = streak_days(streak, today) + 1
    return {"last": today.isoformat(), "days": days, "best": max(days, streak.get("best", 0))}


def streak_days(streak: dict[str, Any], today: date) -> int:
    """Вчерашняя серия ещё жива, более старая - нет."""
    if not streak or date.fromisoformat(streak["last"]) < today - timedelta(days=1):
        return 0
    return streak["days"]


# --- усталость ---


@dataclass(frozen=True)
class Fatigue:
    level: str  # ok | tired | rest
    score: float
    minutes: int  # длина текущего занятия
    quality_drop: float
    latency_ratio: float
    break_until: str | None


def current_session(attempts: list[dict[str, Any]], at: datetime) -> list[dict[str, Any]]:
    """Последние попытки без паузы BREAK между ними. Время самого ответа паузой не считается."""
    session: list[dict[str, Any]] = []
    following = at
    for attempt in reversed(attempts):
        finished = datetime.fromisoformat(attempt["at"])
        if following - finished >= BREAK:
            break
        session.insert(0, attempt)
        following = finished - timedelta(milliseconds=attempt["latency_ms"] or 0)
    return session


def fatigue(attempts: list[dict[str, Any]], at: datetime) -> Fatigue:
    """0.4 * время + 0.35 * падение качества + 0.25 * замедление, каждое слагаемое в 0..1."""
    session = current_session(attempts, at)
    if not session:
        return Fatigue("ok", 0.0, 0, 0.0, 1.0, None)
    ended = datetime.fromisoformat(session[-1]["at"])
    first = session[0]
    started = datetime.fromisoformat(first["at"]) - timedelta(milliseconds=first["latency_ms"] or 0)
    minutes = (ended - started).total_seconds() / 60
    drop, ratio = 0.0, 1.0
    before, last = session[:-FATIGUE_WINDOW], session[-FATIGUE_WINDOW:]
    if len(before) >= FATIGUE_WINDOW:
        quality = [fmean(a["quality"] for a in part) for part in (before, last)]
        drop = max(0.0, quality[0] - quality[1])
        times = [[a["latency_ms"] for a in part if a["latency_ms"]] for part in (before, last)]
        if all(times):
            ratio = median(times[1]) / median(times[0])
    score = 0.4 * min(1.0, minutes / MAX_SESSION_MINUTES)
    score += 0.35 * min(1.0, drop / 0.3) + 0.25 * clamp(ratio - 1, 0.0, 1.0)
    level = "tired" if score >= TIRED else "ok"
    if score >= REST or minutes >= MAX_SESSION_MINUTES:
        level = "rest"
    until = (ended + BREAK).isoformat(timespec="seconds") if level == "rest" else None
    return Fatigue(level, round(score, 3), round(minutes), round(drop, 3), round(ratio, 2), until)


# --- журнал ---


class Log:
    """Один JSON-файл. Методы без await: чтение-изменение-запись не пересекаются.

    scope - предмет или язык: у каждого свои веса форматов, рейд и босс.
    """

    def __init__(self, path: Path, timezone: str):
        self.path = path
        self.zone = ZoneInfo(timezone)  # день меняется в полночь у ученика, а не по UTC

    def today(self) -> date:
        return now().astimezone(self.zone).date()

    def load(self) -> dict[str, Any]:
        empty = {"attempts": [], "formats": {}, "streak": {}, "raids": {}, "bosses": {}}
        return empty | read_json(self.path, f"telemetry {self.path.stem}")

    def _save(self, data: dict[str, Any]) -> None:
        self.path.parent.mkdir(parents=True, exist_ok=True)
        write_json(self.path, data)

    def fatigue(self) -> Fatigue:
        return fatigue(self.load()["attempts"], now())

    def choose_format(self, scope: str, formats: list[str], tired: bool) -> str:
        data = self.load()
        recent = [a["format"] for a in data["attempts"] if a["scope"] == scope and a["format"]]
        return pick_format(formats, data["formats"].get(scope, {}), recent, tired)

    def record(
        self,
        scope: str,
        item: str,
        activity: str,
        quality: float,
        verified: bool,
        *,
        expected: float | None = None,
        format: str | None = None,
        tier: int | None = None,
        hint: bool = False,
        latency_ms: int | None = None,
        tag: str | None = None,
    ) -> None:
        """expected - уровень до ответа; без него вес формата не меняется: сравнить не с чем."""
        data = self.load()
        attempt = {
            "at": now().isoformat(timespec="seconds"),
            "scope": scope,
            "item": item,
            "activity": activity,
            "format": format,
            "tier": tier,
            "quality": round(quality, 3),
            "verified": verified,
            "hint_used": hint,
            "latency_ms": latency_ms,
            "error_tag": tag,
        }
        data["attempts"] = [*data["attempts"], attempt][-MAX_ATTEMPTS:]
        if verified and format and expected is not None:
            weights = data["formats"].setdefault(scope, {})
            result = quality * HINT_FACTOR if hint else quality
            weights[format] = next_weight(weights.get(format, 1.0), result, expected)
        data["streak"] = next_streak(data["streak"], self.today())
        self._save(data)

    def get(self, section: str, scope: str) -> dict[str, Any] | None:
        return self.load()[section].get(scope)

    def put(self, section: str, scope: str, value: dict[str, Any] | None) -> None:
        data = self.load()
        data[section].pop(scope, None)
        if value is not None:
            data[section][scope] = value
        self._save(data)

    def public(self, formats: dict[str, list[str]]) -> dict[str, Any]:
        """formats: scope -> его форматы. Содержимого рейдов и боссов здесь нет: там решения."""
        data = self.load()
        weights = {
            scope: {name: data["formats"].get(scope, {}).get(name, 1.0) for name in names}
            for scope, names in formats.items()
        }
        return {
            "streak_days": streak_days(data["streak"], self.today()),
            "best_streak": data["streak"].get("best", 0),
            "fatigue": asdict(fatigue(data["attempts"], now())),
            "format_weights": weights,
            "recent": data["attempts"][:-11:-1],
        }
