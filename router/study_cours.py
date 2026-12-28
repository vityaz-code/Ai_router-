"""Le cours: что было на уроках. Отдельная лента: на задания, события и карантин она не влияет.

Уроки лежат в /data/sync/cours.json и копятся весь год: по ним видно, что пройдено с прошлой
контрольной. Понятия и методы графа находятся по названию и тексту урока. Что не нашлось, ждёт
решения в короткой очереди; одно решение действует на все одинаковые уроки.
"""

import re
import time
from collections.abc import Iterable
from dataclasses import asdict, dataclass
from datetime import date, timedelta
from functools import lru_cache
from typing import Any

from fastapi import HTTPException
from study_adaptive import Graphs
from study_connectors import LESSON_SOURCES, Record, lessons_since, short_id
from study_subjects import Subjects, normalize
from telemetry import read_json, write_json
from workspaces import NotFound

KEEP_DAYS = 365
MAX_FROM_TEXT = 3  # больше понятий в тексте - это уже перечисление, а не тема урока
INTERRO = re.compile(r"\b(interros?|interrogations?|qcm)\b")


def test_kind(title: str) -> str:
    """Короткая проверка или большая контрольная: у них разный охват."""
    return "interro" if INTERRO.search(normalize(title)) else "ds"


@lru_cache(maxsize=4096)
def lesson_id(label: str, title: str, text: str) -> str:
    return short_id("\0".join((label, normalize(title), normalize(text))))


@dataclass(frozen=True)
class Lesson:
    kind: str  # lesson | test: контрольная из cahier de textes, она отделяет пройденное
    id: str  # общий у уроков с одинаковым названием и текстом
    source: str
    date: str
    label: str
    title: str
    text: str
    subject: str | None
    # mapped | review | no_graph (у предмета нет графа, связывать не с чем) | ignored
    status: str
    reason: str | None = None  # почему в очереди
    concepts: tuple[str, ...] = ()
    methods: tuple[str, ...] = ()  # "понятие:метод"
    candidates: tuple[str, ...] = ()

    def public(self) -> dict[str, Any]:
        return {k: v for k, v in asdict(self).items() if k != "kind"}


class Cours:
    """Методы без await: чтение-изменение-запись не пересекаются."""

    def __init__(self, subjects: Subjects, graphs: Graphs):
        self.subjects, self.graphs = subjects, graphs
        self.memo: dict[tuple[str, str, str], tuple[tuple[str, ...], tuple[str, ...]]] = {}
        self.parsed: list[Lesson] | None = None  # до следующей записи

    # --- хранение ---

    def _load(self) -> dict[str, Any]:
        # read: источник -> когда лента прочитана и удался ли последний опрос.
        empty = {
            "lessons": {},
            "read": {},
            "decisions": {},
            "labels": {},
            "shared": {},
            "tests": {},
        }
        return empty | read_json(self.subjects.data / "sync" / "cours.json", "sync/cours.json")

    def _save(self, data: dict[str, Any]) -> None:
        folder = self.subjects.data / "sync"
        folder.mkdir(parents=True, exist_ok=True)
        write_json(folder / "cours.json", data)
        self.parsed = None

    def merge(self, source: str, lessons: list[Record] | None) -> int:
        """Новый ответ источника. None - ленту прочитать не удалось: прежние уроки остаются."""
        if source not in LESSON_SOURCES:
            return 0
        data = self._load()
        read = data["read"].setdefault(source, {"at": None})
        read["ok"] = lessons is not None
        new = 0
        if lessons is not None:
            read["at"] = time.time()
            start = lessons_since().isoformat()
            oldest = (date.today() - timedelta(days=KEEP_DAYS)).isoformat()
            before = data["lessons"].get(source, {})
            # Внутри прочитанного срока источник прав: убранный учителем урок исчезает.
            kept = {k: r for k, r in before.items() if oldest <= r["published"] < start}
            fresh = {r.key: asdict(r) for r in lessons}
            new = len(fresh.keys() - before.keys())
            data["lessons"][source] = kept | fresh
        self._save(data)
        return new

    def school(self, items: list[dict[str, Any]], labels: dict[str, dict[str, str]]) -> None:
        """Прошедшие контрольные помнит эта лента: из списка заданий они через неделю уходят."""
        data = self._load()
        today = date.today().isoformat()
        tests = {i: t for i, t in data["tests"].items() if t["due"] < today}
        tests |= {
            i["id"]: {"subject": i["subject"], "due": i["due"], "title": i["title"]}
            for i in items
            if i["kind"] == "test" and i["due"]
        }
        if tests != data["tests"] or labels != data["shared"]:
            data["tests"], data["shared"] = tests, labels
            self._save(data)

    # --- связь с графом ---

    def match(self, subject: str, title: str, text: str) -> tuple[tuple[str, ...], tuple[str, ...]]:
        """(понятия, методы). Решает название, а текст - только если название ничего не дало."""
        key = (subject, title, text)
        if key not in self.memo:
            concepts, methods = self.graphs.find(subject, title)
            in_text = self.graphs.find(subject, text)
            if not concepts:
                concepts, methods = in_text
            else:
                methods = methods | {m for m in in_text[1] if m.split(":")[0] in concepts}
            self.memo[key] = tuple(sorted(concepts)), tuple(sorted(methods))
        return self.memo[key]

    def _lesson(self, data: dict[str, Any], record: dict[str, Any]) -> Lesson:
        source, label = record["source"], normalize(record["label"])
        title, text = record["title"], record["text"]
        key = lesson_id(label, title, text)
        decision = data["decisions"].get(key, {})
        known = {**data["shared"].get(source, {}), **data["labels"].get(source, {})}
        subject, reason, candidates = known.get(label), None, ()
        if subject not in self.subjects.catalog.subjects:
            found = self.subjects.resolve(record["label"])
            subject, reason, candidates = found.subject, found.reason, found.candidates
        concepts: tuple[str, ...] = ()
        methods: tuple[str, ...] = ()
        if decision.get("ignore"):
            status, reason = "ignored", None
        elif subject is None:
            status = "review"
        elif not (graph := self.graphs.concepts.get(subject)):
            status = "no_graph"
        else:
            # Понятие могли убрать из графа после решения.
            chosen = tuple(c for c in decision.get("concepts", ()) if c in graph)
            concepts, methods = self.match(subject, title, text)
            if chosen:
                methods = tuple(m for m in methods if m.split(":")[0] in chosen)
                concepts = chosen
            status = "mapped"
            if not concepts or (not chosen and len(concepts) > MAX_FROM_TEXT):
                reason = "too_many_concepts" if concepts else "concept_unknown"
                status, candidates = "review", concepts or tuple(graph)
                concepts = methods = ()
        return Lesson(
            record["kind"], key, source, record["published"], record["label"], title, text,
            subject, status, reason, concepts, methods, tuple(candidates),
        )  # fmt: skip

    def _all(self) -> list[Lesson]:
        if self.parsed is None:
            data = self._load()
            found = [self._lesson(data, r) for s in data["lessons"].values() for r in s.values()]
            self.parsed = sorted(found, key=lambda x: x.date, reverse=True)
        return self.parsed

    def lessons(self, subject: str | None = None) -> list[Lesson]:
        """Проведённые уроки, новые первыми."""
        return [
            x
            for x in self._all()
            if x.kind == "lesson" and (subject is None or x.subject == subject)
        ]

    # --- что пройдено ---

    def topics(
        self, subject: str, after: str | None = None, until: str | None = None
    ) -> dict[str, dict[str, Any]]:
        """Понятие -> методы и дни уроков за срок (after, until], в порядке прохождения."""
        result: dict[str, dict[str, Any]] = {}
        for lesson in reversed(self.lessons(subject)):
            if (after and lesson.date <= after) or (until and lesson.date > until):
                continue
            for concept in lesson.concepts:
                topic = result.setdefault(concept, {"methods": [], "dates": []})
                topic["dates"].append(lesson.date)
                names = [m.split(":")[1] for m in lesson.methods if m.startswith(f"{concept}:")]
                topic["methods"] += [m for m in names if m not in topic["methods"]]
        return result

    def last_test(self, subject: str, kind: str, before: str) -> str | None:
        """Перед DS охват считается от прошлого DS, перед interro - от любой проверки."""
        tests = self._load()["tests"].values()
        past = [(t["due"], t["title"]) for t in tests if t["subject"] == subject]
        past += [
            (x.date, x.title) for x in self._all() if x.kind == "test" and x.subject == subject
        ]
        if kind == "ds":
            past = [(day, title) for day, title in past if test_kind(title) == "ds"]
        return max((day for day, _ in past if day < before), default=None)

    def documents(self, subject: str, concept: str) -> Iterable[str]:
        """Тексты уроков по понятию для промпта, новые первыми, без повторов."""
        seen = set()
        for lesson in self.lessons(subject):
            if concept in lesson.concepts and lesson.id not in seen:
                seen.add(lesson.id)
                yield f"# Cours du {lesson.date} : {lesson.title}\n\n{lesson.text}".rstrip() + "\n"

    # --- очередь ---

    def status(self, configured: Iterable[str]) -> dict[str, Any]:
        """ok - лента прочитана у всех, partial - не у всех: пройденное может быть неполным."""
        data = self._load()
        sources = {}
        for name in configured:
            if name in LESSON_SOURCES:
                read = data["read"].get(name)
                state = "never_read" if read is None else "ok" if read["ok"] else "failed"
                sources[name] = {"status": state, "lessons": len(data["lessons"].get(name, {}))}
        states = {s["status"] for s in sources.values()}
        status = "not_configured" if not states else "ok" if states == {"ok"} else "partial"
        return {"status": status, "sources": sources}

    def review(self, lessons: list[Lesson] | None = None) -> list[dict[str, Any]]:
        """Одинаковые уроки - одна строка со счётчиком."""
        groups: dict[str, dict[str, Any]] = {}
        for lesson in self.lessons() if lessons is None else lessons:
            if lesson.status == "review":
                groups.setdefault(lesson.id, lesson.public() | {"count": 0})["count"] += 1
        return list(groups.values())

    def decide(self, entry_id: str, action: str, value: Any) -> None:
        lesson = next((x for x in self.lessons() if x.id == entry_id), None)
        if lesson is None:
            raise HTTPException(404, "lesson not found")
        data = self._load()
        if action == "subject":
            self.subjects.require(value)
            # Название предмета у источника постоянно, поэтому решение - для всех его уроков.
            data["labels"].setdefault(lesson.source, {})[normalize(lesson.label)] = value
        elif action == "concepts":
            if lesson.subject is None:
                raise HTTPException(409, "assign a subject first")
            if unknown := set(value) - set(self.graphs.concepts.get(lesson.subject, {})):
                raise NotFound(f"unknown concepts in {lesson.subject}: {sorted(unknown)}")
            data["decisions"][entry_id] = {"concepts": value}
        else:
            data["decisions"][entry_id] = {"ignore": True}
        self._save(data)
