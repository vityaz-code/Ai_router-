"""GapDetector: чего не хватает, по каждому измерению отдельно. Только чистые функции.

Виды пробела, важные первыми:
  fragile         - проверено, но ниже цели или школа показала, что тема не держится;
  unverified_only - оценки есть, но ни одну Gemini не подтвердил;
  stale_high      - уровень был высоким, но срок повторения прошёл;
  unseen          - измерение ещё ни разу не оценивалось.
Модуль не знает ни школы, ни языков: оба трека передают ему только числа и даты.
"""

from collections.abc import Iterable
from datetime import date, timedelta
from typing import Any

KINDS = ("fragile", "unverified_only", "stale_high", "unseen")
GOAL = 0.85  # тот же порог, с которого тема и конструкция считаются закрытыми


def proof_of(node: dict[str, Any]) -> dict[str, dict[str, Any]]:
    """Сколько раз каждое измерение подтверждено и когда в последний раз.

    У ответов, данных до появления портрета, дата неизвестна: они подтверждены, но last = None.
    """
    if "proof" in node:
        return node["proof"]
    count = node["verified_answers"]
    return {name: {"verified": count, "last": None} for name in node["dimensions"]} if count else {}


def prove(node: dict[str, Any], scores: Iterable[str], verified: bool, today: date) -> dict:
    """proof после ответа. Вызывается до изменения самой записи."""
    proof = proof_of(node)
    if not verified:
        return proof
    fresh = {
        name: {
            "verified": proof.get(name, {"verified": 0})["verified"] + 1,
            "last": today.isoformat(),
        }
        for name in scores
    }
    return proof | fresh


def expired(last: str | None, today: date, days: int) -> bool:
    """Неизвестная дата - не повод объявлять знание устаревшим."""
    return last is not None and date.fromisoformat(last) + timedelta(days=days) <= today


def detect(
    score: float | None,
    verified: int,
    *,
    goal: float = GOAL,
    overdue: bool = False,
    doubt: bool = False,
) -> str | None:
    """Вид пробела или None. doubt - низкая школьная оценка или перепроверка ещё не отработаны."""
    if score is None:
        return "unseen"
    if not verified:
        return "unverified_only"
    if doubt or score < goal:
        return "fragile"
    return "stale_high" if overdue else None


def dimension(
    name: str,
    score: float | None,
    proof: dict[str, dict[str, Any]],
    goal: float = GOAL,
    **flags: bool,
) -> dict[str, Any]:
    seen = proof.get(name, {"verified": 0, "last": None})
    return {
        "name": name,
        "score": score,
        "verified": seen["verified"],
        "last_verified": seen["last"],
        "goal": goal,
        "gap": detect(score, seen["verified"], goal=goal, **flags),
    }


def worst(dimensions: list[dict[str, Any]]) -> dict[str, Any] | None:
    """Самое важное измерение с пробелом: по виду, затем по оценке, затем по порядку."""
    gaps = [d for d in dimensions if d["gap"]]
    return min(gaps, key=lambda d: (KINDS.index(d["gap"]), d["score"] or 0.0), default=None)


def unit(item: str, title: str, dimensions: list[dict[str, Any]], **about: Any) -> dict[str, Any]:
    """Тема или конструкция целиком. kind None - пробелов нет."""
    weakest = worst(dimensions)
    return {
        "item": item,
        "title": title,
        "kind": weakest and weakest["gap"],
        "dimension": weakest and weakest["name"],
        "dimensions": dimensions,
    } | about


def rank(units: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """Только пробелы, важные первыми. При равенстве - порядок программы."""

    def order(entry: dict[str, Any]) -> tuple[int, float]:
        score = next(d["score"] for d in entry["dimensions"] if d["name"] == entry["dimension"])
        return KINDS.index(entry["kind"]), score or 0.0

    return sorted((u for u in units if u["kind"]), key=order)


def counts(units: list[dict[str, Any]]) -> dict[str, int]:
    """По скольким темам какой пробел главный."""
    return {kind: sum(u["kind"] == kind for u in units) for kind in KINDS}
