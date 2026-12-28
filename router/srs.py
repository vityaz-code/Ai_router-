"""Интервальное повторение языкового трека: чистые функции, даты приходят параметром."""

from datetime import date, timedelta
from typing import Any

from pydantic import Field
from settings import StrictModel
from telemetry import clamp

PASS = 0.6
EASE_MIN, EASE_MAX = 1.3, 2.8
MAX_INTERVAL = 180
RETIRE_AFTER = 4  # столько удачных повторений подряд снимают карточку ошибки


class SrsConfig(StrictModel):
    first: int = Field(ge=1)  # дней после первого удачного ответа
    second: int = Field(ge=1)
    ease: float = Field(ge=EASE_MIN, le=EASE_MAX)


def new_card(config: SrsConfig, due: date) -> dict[str, Any]:
    ease = config.ease
    return {"interval": 0, "ease": ease, "due": due.isoformat(), "reps": 0, "lapses": 0}


def is_due(card: dict[str, Any], today: date) -> bool:
    return date.fromisoformat(card["due"]) <= today


def review(
    card: dict[str, Any],
    quality: float,
    today: date,
    config: SrsConfig,
    verified: bool = True,
    hint: bool = False,
) -> dict[str, Any]:
    """Карточка после ответа.

    Ошибка сбрасывает интервал. Подсказка и непроверенная оценка его не растят: повтор завтра.
    Удачный ответ раньше срока ничего не меняет.
    """
    tomorrow = (today + timedelta(days=1)).isoformat()
    if not verified:
        return card | {"due": tomorrow}
    if quality < PASS:
        ease = round(clamp(card["ease"] - 0.2, EASE_MIN, EASE_MAX), 2)
        lapses = card["lapses"] + 1
        return {"interval": 1, "ease": ease, "due": tomorrow, "reps": 0, "lapses": lapses}
    if not is_due(card, today):
        return card
    if hint:
        return card | {"due": tomorrow}
    reps = card["reps"] + 1
    ease = round(clamp(card["ease"] + 0.1 - (1 - quality) * 0.5, EASE_MIN, EASE_MAX), 2)
    interval = {1: config.first, 2: config.second}.get(reps) or round(card["interval"] * ease)
    interval = int(clamp(interval, 1, MAX_INTERVAL))
    due = (today + timedelta(days=interval)).isoformat()
    return card | {"interval": interval, "ease": ease, "due": due, "reps": reps}
