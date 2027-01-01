"""Каталог вузов: подключаемый источник требований и честная отметка, сверены ли они.

Требования меняются каждый год, поэтому у каждого есть ссылка на официальную страницу, дата, когда
его записали (retrieved), и дата, когда человек сверил его с этой страницей (verified_on). Без
сверки, со старой сверкой или после прошедшего набора требование помечается [UNVERIFIED].
Модель требования не пишет и не проверяет.
"""

import re
from collections.abc import Iterable
from datetime import date, timedelta
from pathlib import Path
from typing import Annotated, Any, Literal, Protocol

import yaml
from facts import MARKER
from pydantic import Field, StringConstraints, model_validator
from settings import StrictModel

ID = re.compile(r"[a-z][a-z0-9_]{0,39}")
LEVELS = ("A1", "A2", "B1", "B2", "C1", "C2")
VALID_DAYS = 180  # дольше сверка не действует: правила приёма обновляются каждый год

Https = Annotated[str, StringConstraints(pattern=r"^https://[a-z0-9.-]+(/[^\s\"<>\\]*)?$")]
Share = Annotated[float, Field(gt=0, le=1)]


class Source(StrictModel):
    url: Https
    retrieved: date
    verified_on: date | None = None  # null - никто ещё не сверял с самой страницей

    @model_validator(mode="after")
    def ordered(self):
        if self.verified_on and self.verified_on < self.retrieved:
            raise ValueError("verified_on is earlier than retrieved")
        return self


class Requirement(StrictModel):
    id: Annotated[str, StringConstraints(pattern=f"^{ID.pattern}$")]
    kind: Literal["subject", "language", "manual"]
    text: Annotated[str, StringConstraints(min_length=1, max_length=500)]
    source: Source
    subject: str | None = None
    minimum: float | None = Field(default=None, gt=0, le=20)  # null - порога на странице нет
    language: str | None = None
    level: Literal[LEVELS] | None = None
    dimensions: dict[str, Share] = {}  # своя цель по измерениям, не требование вуза

    @model_validator(mode="after")
    def complete(self):
        own = {"subject": ("minimum",), "language": ("level", "dimensions"), "manual": ()}
        if self.kind != "manual" and not getattr(self, self.kind):
            raise ValueError(f"{self.id}: {self.kind} is required")
        allowed = {self.kind, *own[self.kind]}
        for name in ("subject", "minimum", "language", "level", "dimensions"):
            if getattr(self, name) and name not in allowed:
                raise ValueError(f"{self.id}: {name} does not belong to kind {self.kind}")
        return self


class University(StrictModel):
    version: Literal[1]
    name: str
    country: str
    programme: str
    intake: int = Field(ge=2000, le=2100)  # год начала учёбы, к которому относятся требования
    requirements: Annotated[list[Requirement], Field(min_length=1)]


class Catalog(Protocol):
    """Источник целей. Другой (например, свой API) подключается классом с этим методом."""

    def load(self) -> dict[str, University]: ...


class FolderCatalog:
    """departments/study/universities/<id>.yaml: один файл - одна цель."""

    def __init__(self, root: Path):
        self.root = root

    def load(self) -> dict[str, University]:
        found = {}
        for path in sorted(self.root.glob("*.yaml")):
            if not ID.fullmatch(path.stem):
                raise RuntimeError(f"universities/{path.name}: bad id")
            raw = yaml.safe_load(path.read_text(encoding="utf-8"))
            found[path.stem] = University.model_validate(raw)
        return found


def check(
    catalog: dict[str, University], subjects: Iterable[str], languages: dict[str, Iterable[str]]
) -> None:
    """languages: код -> измерения трека. Опечатка видна при запуске, а не молчит в портрете."""
    subjects = set(subjects)
    for target_id, target in catalog.items():
        ids = [r.id for r in target.requirements]
        if len(ids) != len(set(ids)):
            raise RuntimeError(f"universities/{target_id}: requirement ids repeat")
        spoken = [r.language for r in target.requirements if r.language]
        if len(spoken) != len(set(spoken)):
            raise RuntimeError(f"universities/{target_id}: one requirement per language")
        for need in target.requirements:
            where = f"universities/{target_id}: {need.id}"
            if need.subject and need.subject not in subjects:
                raise RuntimeError(f"{where}: unknown subject {need.subject!r}")
            if need.language and need.language not in languages:
                raise RuntimeError(f"{where}: unknown language {need.language!r}")
            if need.language and (bad := set(need.dimensions) - set(languages[need.language])):
                raise RuntimeError(f"{where}: unknown dimensions {sorted(bad)}")


def trust(source: Source, intake: int, today: date) -> dict[str, Any]:
    """Отметка требования. reason: not_checked, outdated, intake_passed или None."""
    if today.year > intake:
        reason = "intake_passed"
    elif source.verified_on is None or source.verified_on > today:
        reason = "not_checked"
    elif source.verified_on + timedelta(days=VALID_DAYS) < today:
        reason = "outdated"
    else:
        reason = None
    return {
        "verification": MARKER if reason else "verified",
        "reason": reason,
        "source_url": source.url,
        "retrieved": source.retrieved.isoformat(),
        "verified_on": source.verified_on and source.verified_on.isoformat(),
    }
