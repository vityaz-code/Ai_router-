"""Предметы отдела study: канонические ID, алиасы и отдельные папки каждого предмета."""

import re
import unicodedata
from dataclasses import dataclass
from pathlib import Path
from typing import Literal

import yaml
from pydantic import Field
from settings import StrictModel
from workspaces import InvalidPath, NotFound, plain_folder

ID = re.compile(r"[a-z][a-z0-9_]{0,39}")
FOLDERS = ("diaries", "materials", "skills")
LANGUAGE_PREFIX = "lang_"  # diaries/lang_es и другие принадлежат languages.py
SHORT_ALIAS = 4  # короче - легко спутать с обычным словом: "ses", "si"


class Student(StrictModel):
    level: str
    subjects: list[str] = []
    timezone: str = "Europe/Paris"  # когда у ученика начинается новый день


class Subject(StrictModel):
    name: str
    tracks: list[str] = Field(min_length=1)
    aliases: list[str] = Field(min_length=1)


class Catalog(StrictModel):
    version: Literal[1]
    student: Student
    low_grade_ratio: float = Field(gt=0, lt=1)
    target_grade: float = Field(default=16.0, gt=0, le=20)  # цель ученика, из 20
    review_days: int = Field(default=30, ge=1, le=365)  # через сколько дней тему пора освежить
    levels: list[str]
    tracks: dict[str, str]
    subjects: dict[str, Subject]


@dataclass(frozen=True)
class Resolution:
    subject: str | None
    reason: str | None = None
    candidates: tuple[str, ...] = ()


def words(text: str) -> list[str]:
    """Слова без акцентов и пунктуации, регистр сохраняется."""
    text = text.replace("œ", "oe").replace("Œ", "OE")
    text = "".join(c for c in unicodedata.normalize("NFKD", text) if not unicodedata.combining(c))
    return re.findall(r"[A-Za-z0-9]+", text)


def normalize(text: str) -> str:
    return " ".join(words(text)).lower()


def find_phrases(text: str, phrases: dict[str, set[str]]) -> set[str]:
    """Значения фраз, найденных в тексте целыми словами.

    Фраза внутри более длинной найденной не считается: "physique" в "éducation physique".
    """
    raw = words(text)
    lower = [w.lower() for w in raw]
    spans = []
    for phrase, values in phrases.items():
        parts = phrase.split()
        for start in range(len(lower) - len(parts) + 1):
            end = start + len(parts)
            if lower[start:end] != parts:
                continue
            short = len(parts) == 1 and len(phrase) <= SHORT_ALIAS
            if short and len(raw) > 1 and not raw[start].isupper():
                continue
            spans.append((start, end, values))
    found: set[str] = set()
    for start, end, values in spans:
        if not any(s <= start and end <= e and e - s > end - start for s, e, _ in spans):
            found |= values
    return found


class Subjects:
    def __init__(self, config: Path, data: Path):
        raw = yaml.safe_load(config.read_text(encoding="utf-8"))
        self.catalog = Catalog.model_validate(raw)
        self.data = data
        self._check(self.catalog)
        self.aliases: dict[str, set[str]] = {}
        for subject_id, subject in self.catalog.subjects.items():
            for alias in subject.aliases:
                self.aliases.setdefault(normalize(alias), set()).add(subject_id)

    @staticmethod
    def _check(catalog: Catalog) -> None:
        def fail(message: str):
            raise RuntimeError(f"study_subjects.yaml: {message}")

        if catalog.student.level not in catalog.levels:
            fail(f"unknown student level {catalog.student.level!r}")
        if unknown := set(catalog.student.subjects) - set(catalog.subjects):
            fail(f"unknown student subjects {sorted(unknown)}")
        for subject_id, subject in catalog.subjects.items():
            if not ID.fullmatch(subject_id):
                fail(f"bad subject id {subject_id!r}")
            if subject_id.startswith(LANGUAGE_PREFIX):
                fail(f"{subject_id}: {LANGUAGE_PREFIX}* is reserved for the languages track")
            if unknown := set(subject.tracks) - set(catalog.tracks):
                fail(f"{subject_id}: unknown tracks {sorted(unknown)}")
            if any(not normalize(alias) for alias in subject.aliases):
                fail(f"{subject_id}: empty alias")

    def require(self, subject: str) -> Subject:
        """Только точный канонический ID из словаря: путь из ввода клиента не строится."""
        try:
            return self.catalog.subjects[subject]
        except KeyError:
            raise NotFound(f"unknown subject: {subject}") from None

    def active(self) -> list[str]:
        return self.catalog.student.subjects or list(self.catalog.subjects)

    def level_reached(self, level: str) -> bool:
        levels = self.catalog.levels
        return levels.index(level) <= levels.index(self.catalog.student.level)

    def folder(self, kind: str, subject: str) -> Path:
        """diaries|materials|skills/<subject>. Симлинк на чужую папку отклоняется."""
        self.require(subject)
        if kind not in FOLDERS:
            raise InvalidPath(f"unknown folder: {kind}")
        return plain_folder(self.data / kind / subject)

    def resolve(self, label: str) -> Resolution:
        """Название из внешнего источника -> канонический ID или причина карантина."""
        # Общие алиасы ("LV2", "Sciences") решают, только если точного названия рядом нет.
        exact = {a: ids for a, ids in self.aliases.items() if len(ids) == 1}
        found = find_phrases(label, exact) or find_phrases(label, self.aliases)
        if not found:
            return Resolution(None, "unknown_subject")
        active = found & set(self.active())
        if not active:
            return Resolution(None, "subject_not_followed", tuple(sorted(found)))
        if len(active) > 1:
            return Resolution(None, "ambiguous_subject", tuple(sorted(active)))
        return Resolution(active.pop())
