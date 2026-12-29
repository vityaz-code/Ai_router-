"""Навыки языкового трека: чистые функции, дата приходит параметром.

Навык - это одна конструкция. Его открывает и растит только ответ, который Gemini подтвердил:
просмотр ленты, непроверенная оценка и отклонённая оценка XP не дают. Один и тот же ответ,
как и второй за день в том же формате, повторно не засчитывается. Открытый навык не закрывается и XP
не теряет: о забывании говорит срок повторения (due).
"""

from datetime import date
from typing import Any

from facts import MARKER
from srs import PASS

TIERS = (0, 20, 45, 80, 120)  # сколько XP нужно для ступеней 1-5
ON_TIME, EARLY = 10, 4  # первый ответ или ответ в срок дороже ответа раньше срока


def new_skill() -> dict[str, Any]:
    """counted - форматы, засчитанные за день day."""
    return {"unlocked": False, "xp": 0, "evidence": 0, "unverified": 0, "day": None, "counted": []}


def tier(xp: int) -> int:
    return sum(xp >= need for need in TIERS)


def answered(
    skill: dict[str, Any],
    *,
    quality: float,
    verified: bool,
    known: bool,
    on_time: bool,
    hint: bool,
    format: str,
    today: date,
) -> tuple[dict[str, Any], str | None, int]:
    """Навык после ответа, что произошло и сколько XP начислено.

    known - после ответа конструкция знакома (этот же порог открывает следующие, i+1).
    Событие: unlocked, level_up, xp, repeat, unverified или None, если ответ неудачный.
    """
    if quality < PASS:
        return skill, None, 0
    if not verified:
        return skill | {"unverified": skill["unverified"] + 1}, "unverified", 0
    day = today.isoformat()
    counted = skill["counted"] if skill["day"] == day else []
    opens = known and not skill["unlocked"]
    if format in counted:
        # Засчитан раньше, но открыть навык второй ответ может: первый мог быть с подсказкой.
        return (
            skill | {"unlocked": skill["unlocked"] or opens},
            "unlocked" if opens else "repeat",
            0,
        )
    gained = (ON_TIME if on_time else EARLY) // (2 if hint else 1)
    after = skill | {
        "unlocked": skill["unlocked"] or opens,
        "xp": skill["xp"] + gained,
        "evidence": skill["evidence"] + 1,
        "day": day,
        "counted": [*counted, format],
    }
    grew = skill["unlocked"] and tier(after["xp"]) > tier(skill["xp"])
    return after, "unlocked" if opens else "level_up" if grew else "xp", gained


def public(skill: dict[str, Any], skill_id: str, due: bool) -> dict[str, Any]:
    """SkillNode клиента. tier 0 - ещё не открыт; next_xp None - ступень последняя."""
    now = tier(skill["xp"])
    if skill["unlocked"]:
        verification = "verified"
    else:
        verification = MARKER if skill["unverified"] else None
    return {
        "id": skill_id,
        "unlocked": skill["unlocked"],
        "tier": now if skill["unlocked"] else 0,
        "max_tier": len(TIERS),
        "xp": skill["xp"],
        "tier_xp": TIERS[now - 1],
        "next_xp": TIERS[now] if now < len(TIERS) else None,
        "evidence": skill["evidence"],
        "unverified": skill["unverified"],
        "verification": verification,
        "due": due and skill["unlocked"],
    }


def target_tier(node: dict[str, Any]) -> int:
    """Ступень, к которой ведёт карточка ленты."""
    return min(node["max_tier"], node["tier"] + 1)
