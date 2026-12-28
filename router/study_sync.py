"""Синхронизация PRONOTE + Classroom + почта: слияние, изменения, карантин, свежесть.

Для каждого источника хранится последний удачный снимок. Общий список всегда собирается
заново из снимков и решений пользователя, поэтому сбой одного источника ничего не удаляет,
а решение по карантину применяется без нового запроса к школе.
"""

import asyncio
import contextlib
import json
import logging
import re
import time
import uuid
from dataclasses import asdict, dataclass, replace
from datetime import UTC, date, datetime, timedelta
from pathlib import Path
from typing import Any

from diaries import DiaryDamaged
from fastapi import HTTPException
from study_adaptive import Graphs, Mastery, write_json
from study_connectors import (
    PARIS,
    SOURCES,
    Connector,
    Fetched,
    Record,
    SourceError,
    Window,
    short_id,
)
from study_cours import Cours
from study_grades import Grades
from study_subjects import Subjects, normalize

FETCH_TIMEOUT = 240
STALE_SECONDS = 24 * 3600
AUTH_RETRY_SECONDS = 3600  # повторные входы с неверным паролем PRONOTE блокирует
MAX_EVENTS = 200
SIMILAR = 0.6
MAX_DUE_DISTANCE = 14
ASSIGNMENTS = {"homework", "test"}
TASK_EVENTS = {"new_homework", "new_test", "deadline_changed", "quarantined"}

log = logging.getLogger("uvicorn.error")

STOPWORDS = set(
    "les des une pour dans sur avec par aux est sont vous votre nous cette ces que qui faire fait "
    "rendre devoir devoirs exercice exercices exos page pages classroom voir travail maison".split()
)
# Номера, по которым учителя называют работы: "DM n°3" и "DM 4" - точно разные задания.
NUMBERED = re.compile(r"\b(dm|ds|tp|td|fiche)s? (?:n |no |numero )?(\d+)\b")


def ref(record: Record) -> str:
    return f"{record.source}:{record.key}"


def terms(text: str) -> set[str]:
    return {w for w in normalize(text).split() if len(w) > 2 and w not in STOPWORDS}


def similarity(a: Record, b: Record) -> float:
    """0..1: насколько похоже, что это одно и то же задание."""
    text_a, text_b = f"{a.title} {a.text}", f"{b.title} {b.text}"
    numbers_a, numbers_b = (set(NUMBERED.findall(normalize(t))) for t in (text_a, text_b))
    kinds = {k for k, _ in numbers_a} & {k for k, _ in numbers_b}
    if kinds:
        same = {n for n in numbers_a if n[0] in kinds} & {n for n in numbers_b if n[0] in kinds}
        return 1.0 if same else 0.0
    best = 0.0
    for small, large in (
        (terms(a.title), terms(text_b)),
        (terms(b.title), terms(text_a)),
        (terms(text_a), terms(text_b)),
        (terms(text_b), terms(text_a)),
    ):
        if len(small) >= 2:  # одно общее слово ничего не доказывает
            best = max(best, len(small & large) / len(small))
    return best


def assign_keys(previous: list[Record], fresh: list[Record], window_start: str) -> list[Record]:
    """Узнаёт прежние записи источника без постоянных ID: точно, со сдвинутым сроком, с правкой.

    Запись, чей старый срок уже вышел за окно, не переносится: еженедельное "Réviser" -
    это новое задание, а не сдвиг.
    """
    result: list[Record | None] = [None] * len(fresh)
    left = [r for r in previous if r.key]

    def same(*names: str):
        return lambda a, b: all(getattr(a, n) == getattr(b, n) for n in names)

    exact = same("kind", "label", "title", "text", "due", "published", "out_of")
    moved = same("kind", "label", "title", "text")
    edited = same("label", "due")
    rules = (
        exact,
        lambda old, new: bool(old.due and new.due) and old.due >= window_start and moved(old, new),
        lambda old, new: bool(new.due) and edited(old, new) and similarity(old, new) >= SIMILAR,
    )
    for rule in rules:
        for index, record in enumerate(fresh):
            if result[index] is None and (old := next((r for r in left if rule(r, record)), None)):
                left.remove(old)
                result[index] = replace(record, key=old.key)
    return [r or replace(f, key=uuid.uuid4().hex) for r, f in zip(result, fresh, strict=True)]


@dataclass
class Item:
    """Слитая запись. records: источник -> исходная запись."""

    subject: str
    records: dict[str, Record]
    id: str = ""

    def _pick(self, name: str, order: tuple[str, ...]) -> Any:
        values = (getattr(self.records[s], name) for s in order if s in self.records)
        return next((v for v in values if v not in (None, "", ())), None)

    @property
    def leading(self) -> Record:
        return next(self.records[s] for s in SOURCES if s in self.records)

    @property
    def refs(self) -> set[str]:
        return {ref(r) for r in self.records.values()}

    @property
    def kind(self) -> str:
        kinds = {r.kind for r in self.records.values()}
        return "test" if "test" in kinds else self.leading.kind

    def dump(self) -> dict[str, Any]:
        official = ("pronote", "classroom", "mail")  # срок и оценка
        content = ("classroom", "pronote", "mail")  # текст и вложения
        graded = next(
            (
                self.records[s]
                for s in official
                if s in self.records and self.records[s].grade is not None
            ),
            self.leading,
        )
        due = self._pick("due", official)
        return {
            "id": self.id,
            "subject": self.subject,
            "kind": self.kind,
            "title": self._pick("title", content),
            "text": self._pick("text", content) or "",
            "due": due,
            "published": self._pick("published", official),
            "attachments": self._pick("attachments", content) or [],
            "grade": graded.grade,
            "out_of": graded.out_of,
            "sources": sorted(self.records, key=SOURCES.index),
            "refs": sorted(self.refs),
            # Источники называют разные сроки: действует PRONOTE, но расхождение видно.
            "due_conflict": {s: r.due for s, r in self.records.items() if r.due and r.due != due},
        }


# Что можно решить по записи карантина в зависимости от причины.
ACTIONS = {
    "unknown_subject": {"assign", "discard"},
    "ambiguous_subject": {"assign", "discard"},
    "subject_not_followed": {"assign", "discard"},
    "no_due_date": {"due", "discard"},
    "ambiguous_duplicate": {"merge", "separate", "discard"},
    "concept_unknown": {"concept", "discard"},
}


async def read(connector: Connector, window: Window) -> tuple[str, str | None, Fetched | None]:
    """Один опрос источника: (статус, подробность, записи). Исключений не бросает."""
    try:
        fetched = await asyncio.wait_for(asyncio.to_thread(connector.fetch, window), FETCH_TIMEOUT)
    except SourceError as exc:
        return exc.kind, exc.detail, None
    except TimeoutError:
        return "unavailable", "timed out", None
    except Exception as exc:
        # Чужая библиотека может упасть как угодно. Текст ошибки не пишем: в нём бывают данные.
        return "invalid_response", type(exc).__name__, None
    return "ok", None, fetched


class Sync:
    def __init__(
        self,
        subjects: Subjects,
        graphs: Graphs,
        mastery: Mastery,
        connectors: list[Connector],
    ):
        self.subjects = subjects
        self.graphs = graphs
        self.mastery = mastery
        self.cours = Cours(subjects, graphs)
        self.grades = Grades(subjects, graphs, mastery, self.cours)
        self.replace(connectors)
        self.lock = asyncio.Lock()

    def replace(self, connectors: list[Connector]) -> None:
        """Новые учётные данные. После запуска вызывать только под self.lock."""
        self.connectors = {c.name: c for c in connectors}

    def attempt(self, connector: Connector) -> tuple[str, str | None, float] | None:
        """Итог последнего опроса с этими же данными входа: (статус, подробность, время)."""
        data = self._load()["sources"].get(connector.name)
        if not data or data["fingerprint"] != connector.fingerprint:
            return None
        # Прочитано не всё, но вход удался: для экрана подключений это исправный источник.
        status = "ok" if data["status"] == "partial" else data["status"]
        return status, data["detail"], data["attempted_at"]

    # --- хранение ---

    def _folder(self, name: str) -> Path:
        path = self.subjects.data / name
        path.mkdir(parents=True, exist_ok=True)
        return path

    def _load(self) -> dict[str, Any]:
        path = self._folder("sync") / "state.json"
        empty = {"sources": {}, "items": [], "events": [], "decisions": {}, "labels": {}}
        try:
            return empty | json.loads(path.read_text(encoding="utf-8"))
        except FileNotFoundError:
            return empty
        except ValueError:
            raise DiaryDamaged("sync/state.json is not valid JSON") from None

    def _save(self, state: dict[str, Any], quarantine: list[dict[str, Any]]) -> None:
        folder = self._folder("quarantine")
        current = {f"{entry['id']}.json" for entry in quarantine}
        for entry in quarantine:
            write_json(folder / f"{entry['id']}.json", entry)
        for path in folder.glob("*.json"):
            if path.name not in current:
                path.unlink()
        write_json(self._folder("sync") / "state.json", state)

    def quarantine(self) -> list[dict[str, Any]]:
        files = sorted(self._folder("quarantine").glob("*.json"))
        return [json.loads(path.read_text(encoding="utf-8")) for path in files]

    # --- опрос источников ---

    async def run(self, force: bool = False) -> dict[str, Any]:
        if self.lock.locked():
            raise HTTPException(409, "sync is already running")
        async with self.lock:
            state = self._load()
            today = datetime.now(PARIS).date()
            window = Window(today - timedelta(days=7), today + timedelta(days=60))
            await asyncio.gather(
                *(self._poll(c, state["sources"], window, force) for c in self.connectors.values())
            )
            events = self._rebuild(state)
            return self.report(state, events)

    async def _poll(
        self, connector: Connector, sources: dict[str, Any], window: Window, force: bool
    ) -> None:
        old = sources.get(connector.name, {})
        now = time.time()
        if (
            not force
            and old.get("status") == "auth_error"
            and old.get("fingerprint") == connector.fingerprint
            and now - old["attempted_at"] < AUTH_RETRY_SECONDS
        ):
            return  # с теми же данными вход снова не удастся
        status, detail, fetched = await read(connector, window)
        new = {
            "records": old.get("records", []),
            "last_success_at": old.get("last_success_at"),
            "attempted_at": now,
            "fingerprint": connector.fingerprint,
            "status": status,
            "detail": detail,
            "warnings": [],
        }
        self.cours.merge(connector.name, fetched.lessons if fetched else None)
        if fetched is not None:
            previous = [Record.load(r) for r in new["records"]]
            # Сбой вкладки - не удаление записей: иначе завтра они вернулись бы как новые.
            kept = [r for r in previous if any(owns(r) for owns in fetched.unread)]
            previous = [r for r in previous if r not in kept]
            keyed = [r for r in fetched.records if r.key]
            unkeyed = [r for r in fetched.records if not r.key]
            keyed += assign_keys(previous, unkeyed, window.start.isoformat())
            # Повтор одного ключа в ответе источника - та же запись.
            unique = {r.key: r for r in kept + keyed}
            new["records"] = [asdict(r) for r in unique.values()]
            new["last_success_at"] = now
            new["warnings"] = fetched.warnings
            if fetched.warnings:
                new["status"] = "partial"
        log.info(
            "study source=%s status=%s records=%d",
            connector.name,
            new["status"],
            len(new["records"]),
        )
        sources[connector.name] = new

    # --- слияние ---

    def _merge(self, state: dict[str, Any]) -> tuple[list[Item], list[dict[str, Any]]]:
        items: list[Item] = []
        quarantine: list[dict[str, Any]] = []

        def hold(record: Record, reason: str, candidates: Any = (), subject: str | None = None):
            quarantine.append(
                {
                    "id": short_id(ref(record)),
                    "ref": ref(record),
                    "reason": reason,
                    "actions": sorted(ACTIONS[reason]),
                    "subject": subject,
                    "candidates": list(candidates),
                    "record": asdict(record),
                }
            )

        for source in SOURCES:  # порядок задаёт приоритет: сначала PRONOTE
            for data in state["sources"].get(source, {}).get("records", []):
                record = Record.load(data)
                decision = state["decisions"].get(ref(record), {})
                if decision.get("discard"):
                    continue
                label = normalize(record.label)
                subject = decision.get("subject") or state["labels"].get(source, {}).get(label)
                if subject not in self.subjects.catalog.subjects:
                    found = self.subjects.resolve(record.label)
                    if not found.subject:
                        hold(record, found.reason, found.candidates)
                        continue
                    subject = found.subject
                if decision.get("due"):
                    record = replace(record, due=decision["due"])
                if source == "mail" and record.kind in ASSIGNMENTS and not record.due:
                    hold(record, "no_due_date", subject=subject)
                    continue
                target = self._duplicate(record, subject, items, decision)
                if isinstance(target, list):
                    candidates = [
                        {
                            "item_id": short_id(ref(i.leading)),
                            "title": i.leading.title,
                            "due": i.leading.due,
                        }
                        for i in target
                    ]
                    hold(record, "ambiguous_duplicate", candidates, subject)
                elif target:
                    target.records[source] = record
                else:
                    items.append(Item(subject, {source: record}))
        return items, quarantine

    @staticmethod
    def _duplicate(
        record: Record, subject: str, items: list[Item], decision: dict[str, Any]
    ) -> Item | list[Item] | None:
        """Запись-дубль, None или список, если подходят несколько."""
        if wanted := decision.get("merge"):
            return next((i for i in items if wanted in i.refs), None)
        if decision.get("separate") or record.kind == "message":
            return None
        strong = []
        for item in items:
            other = item.leading
            if item.subject != subject or record.source in item.records:
                continue
            if (record.kind in ASSIGNMENTS) != (
                other.kind in ASSIGNMENTS
            ) or other.kind == "message":
                continue
            same_due = bool(record.due) and record.due == other.due
            if record.due and other.due:
                distance = date.fromisoformat(record.due) - date.fromisoformat(other.due)
                if abs(distance.days) > MAX_DUE_DISTANCE:
                    continue
            both_tests = record.kind == other.kind == "test" and same_due
            if both_tests or max(similarity(record, r) for r in item.records.values()) >= SIMILAR:
                strong.append((same_due, item))
        if any(same for same, _ in strong):
            strong = [pair for pair in strong if pair[0]]
        found = [item for _, item in strong]
        return found if len(found) > 1 else (found[0] if found else None)

    # --- изменения ---

    def _rebuild(self, state: dict[str, Any]) -> list[dict[str, Any]]:
        items, quarantine = self._merge(state)
        before = {r: old for old in state["items"] for r in old["refs"]}
        events: list[dict[str, Any]] = []
        dumped = []
        used: set[str] = set()
        for item in items:
            matched = [before[r] for r in sorted(item.refs) if r in before]
            old = next((o for o in matched if o["id"] not in used), None)
            item.id = old["id"] if old else short_id(ref(item.leading))
            used.add(item.id)
            new = item.dump()
            dumped.append(new)
            events += self._changes(old, new)
            if self._low(new):
                self._link_grade(item, old, new, state, events, quarantine)
            for stale in matched:
                if stale["id"] != new["id"] or stale["subject"] != new["subject"]:
                    self._material(stale).unlink(missing_ok=True)
            if new["kind"] in ASSIGNMENTS:
                self._write_material(new)
        known = {entry["id"] for entry in self.quarantine()}
        events += [
            {
                "type": "quarantined",
                "at": datetime.now(UTC).isoformat(timespec="seconds"),
                "quarantine_id": entry["id"],
                "reason": entry["reason"],
                "title": entry["record"]["title"],
            }
            for entry in quarantine
            if entry["id"] not in known
        ]
        state["items"] = dumped
        self.cours.school(dumped, state["labels"])
        # После контрольных: по ним и урокам видно, о чём была работа без темы в названии.
        for new in dumped:
            if new["kind"] == "grade":
                concepts = new.get("concepts") or self.graphs.match(new["subject"], new["title"])
                self.grades.from_school(new, concepts)
        state["events"] = (state["events"] + events)[-MAX_EVENTS:]
        self._save(state, quarantine)
        return events

    @staticmethod
    def _event(kind: str, item: dict[str, Any], **extra: Any) -> dict[str, Any]:
        return {
            "type": kind,
            "at": datetime.now(UTC).isoformat(timespec="seconds"),
            "item_id": item["id"],
            "subject": item["subject"],
            "title": item["title"],
            "due": item["due"],
            **extra,
        }

    def _changes(self, old: dict | None, new: dict[str, Any]) -> list[dict[str, Any]]:
        if new["kind"] not in ASSIGNMENTS:
            return []
        created = "new_test" if new["kind"] == "test" else "new_homework"
        if old is None:
            return [self._event(created, new)]
        events = []
        if new["kind"] == "test" and old["kind"] != "test":
            events.append(self._event(created, new))
        if old["due"] != new["due"]:
            events.append(self._event("deadline_changed", new, previous_due=old["due"]))
        return events

    def _low(self, item: dict[str, Any]) -> bool:
        if item["kind"] != "grade" or item["grade"] is None or not item["out_of"]:
            return False
        return item["grade"] / item["out_of"] < self.subjects.catalog.low_grade_ratio

    def _link_grade(self, item: Item, old, new, state, events, quarantine) -> None:
        """Низкая оценка -> понятия на перепроверку. Не понятно, какие, - в карантин."""
        subject = new["subject"]
        decision = next(
            (
                d["concept"]
                for r in item.refs
                if (d := state["decisions"].get(r, {})).get("concept")
            ),
            None,
        )
        concepts = [decision] if decision else self.graphs.match(subject, new["title"])
        fresh = old is None or not self._low(old) or old["grade"] != new["grade"]
        if fresh or (decision and old.get("concepts") != concepts):
            score = f"{new['grade']:g}/{new['out_of']:g}"
            for concept in concepts:
                self.mastery.mark_recheck(subject, concept, f"note {score} : {new['title']}")
            if fresh:
                events.append(self._event("low_grade", new, grade=score, concepts=concepts))
        new["concepts"] = concepts
        if not concepts and self.graphs.concepts.get(subject):
            record = item.leading
            quarantine.append(
                {
                    "id": short_id(ref(record)),
                    "ref": ref(record),
                    "reason": "concept_unknown",
                    "actions": sorted(ACTIONS["concept_unknown"]),
                    "subject": subject,
                    "candidates": list(self.graphs.concepts[subject]),
                    "record": asdict(record),
                }
            )

    def _material(self, item: dict[str, Any]) -> Path:
        return self.subjects.folder("materials", item["subject"]) / f"{item['id']}.md"

    def _write_material(self, item: dict[str, Any]) -> None:
        lines = [f"# {item['title']}", "", f"- Échéance : {item['due'] or 'non précisée'}"]
        lines.append(f"- Sources : {', '.join(item['sources'])}")
        lines += [
            f"- Pièce jointe : {name}{f' ({url})' if url else ''}"
            for name, url in item["attachments"]
        ]
        text = "\n".join([*lines, "", item["text"]]).rstrip() + "\n"
        path = self._material(item)
        with contextlib.suppress(FileNotFoundError):
            if path.read_text(encoding="utf-8") == text:
                return  # время изменения показывает, что задание действительно менялось
        path.write_text(text, encoding="utf-8")

    # --- отчёт ---

    def report(self, state: dict[str, Any], events: list[dict[str, Any]]) -> dict[str, Any]:
        now = time.time()
        sources = {}
        for name in SOURCES:
            data = state["sources"].get(name)
            if name not in self.connectors:
                sources[name] = {"status": "not_configured"}
                continue
            success = data and data["last_success_at"]
            age = int(now - success) if success else None
            status = data["status"] if data else "never_synced"
            sources[name] = {
                "status": status,
                "detail": data and data["detail"],
                "last_success_at": success
                and datetime.fromtimestamp(success, UTC).isoformat(timespec="seconds"),
                "age_seconds": age,
                "stale": status not in {"ok", "partial"} or age is None or age > STALE_SECONDS,
                "records": len(data["records"]) if data else 0,
                "warnings": data["warnings"] if data else [],
            }
        active = [s for s in sources.values() if s["status"] != "not_configured"]
        fresh = [s for s in active if not s["stale"]]
        complete = [s for s in fresh if s["status"] == "ok"]
        status = "ok" if len(complete) == len(active) else "partial" if fresh else "failed"
        return {
            "status": status if active else "not_configured",
            "sources": sources,
            # null - не знаем: хотя бы один источник не ответил или прочитан не полностью.
            "no_new_tasks": not any(e["type"] in TASK_EVENTS for e in events)
            if active and status == "ok"
            else None,
            "events": events,
            "quarantine": len(self.quarantine()),
            "cours": self.cours.status(self.connectors) | {"review": len(self.cours.review())},
        }

    def current(self) -> dict[str, Any]:
        """Последнее известное состояние, без обращения к источникам."""
        state = self._load()
        report = self.report(state, state["events"])
        del report["no_new_tasks"]
        items = sorted(state["items"], key=lambda i: (i["due"] or "9999", i["subject"]))
        return report | {"items": items}

    # --- карантин ---

    async def resolve(
        self, entry_id: str, action: str, value: Any, remember: bool
    ) -> dict[str, Any]:
        if self.lock.locked():
            raise HTTPException(409, "sync is running, retry")
        async with self.lock:
            entry = next((e for e in self.quarantine() if e["id"] == entry_id), None)
            if entry is None:
                raise HTTPException(404, "quarantine entry not found")
            if action not in entry["actions"]:
                raise HTTPException(409, f"allowed actions for this entry: {entry['actions']}")
            state = self._load()
            decision = state["decisions"].setdefault(entry["ref"], {})
            record = entry["record"]
            if action == "assign":
                self.subjects.require(value)
                decision["subject"] = value
                if remember:
                    labels = state["labels"].setdefault(record["source"], {})
                    labels[normalize(record["label"])] = value
            elif action == "concept":
                self.graphs.get(entry["subject"], value)
                decision["concept"] = value
            elif action == "merge":
                target = next((c for c in entry["candidates"] if c["item_id"] == value), None)
                if target is None:
                    raise HTTPException(400, "item_id must be one of the candidates")
                decision["merge"] = self._ref_of(state, value)
            elif action == "due":
                decision["due"] = value
            else:
                decision[action] = True  # separate | discard
            events = self._rebuild(state)
            return {"id": entry_id, "action": action, "events": events}

    @staticmethod
    def _ref_of(state: dict[str, Any], item_id: str) -> str:
        """Кандидат обозначен хешем ведущей записи, а не id из items: тот мог достаться по наследству."""
        for name, source in state["sources"].items():
            for record in source["records"]:
                if short_id(value := f"{name}:{record['key']}") == item_id:
                    return value
        raise HTTPException(409, "the candidate is gone, run sync again")
