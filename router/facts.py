"""Общее для отделов: разбор предварительной проверки Gemini и блоков в ответах моделей."""

import re
from dataclasses import dataclass
from typing import Literal

MARKER = "[UNVERIFIED]"


@dataclass(frozen=True)
class FactsCheck:
    status: Literal["checked", "none", "unverified"]
    reason: str | None = None
    facts: str | None = None


def parse_facts(text: str, finish_reason: str = "stop") -> FactsCheck:
    """Первая строка - "FACTS: NONE" или "FACTS: CHECKED", дальше список фактов.

    Оборванный ответ не засчитывается: в пропавшей части могли быть [ERROR] и [UNVERIFIED].
    """
    match = re.match(r"\W*FACTS:\W*(NONE|CHECKED)\b\W*?(?:\n|$)", text)
    if not match:
        return FactsCheck("unverified", "invalid_verdict")
    if finish_reason != "stop":
        return FactsCheck("unverified", "incomplete", text[match.end() :].strip() or None)
    if match[1] == "NONE":
        return FactsCheck("none")
    facts = text[match.end() :].strip()
    if not facts:
        return FactsCheck("unverified", "invalid_verdict")
    if MARKER in facts:
        return FactsCheck("unverified", "inconclusive", facts)
    return FactsCheck("checked", facts=facts)


def block(text: str, tag: str) -> str:
    match = re.search(rf"^<{tag}>[ \t]*\n(.*?)^</{tag}>[ \t]*$", text, re.S | re.M)
    return match[1].strip() if match else ""
