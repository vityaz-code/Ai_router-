"""Готовность к контрольным по шкале 20 и план до даты. Только формулы, моделей здесь нет.

Балл темы = 20 · худшее из четырёх измерений, с учётом методов, которые были на уроках.
Пока готовность не доказана, балл не поднимается выше "цель минус 1". Поэтому балл достигает
цели тогда и только тогда, когда тема готова.
"""

import math
from datetime import date, datetime, timedelta
from statistics import fmean
from typing import Any

from study_adaptive import DIMENSIONS, MIN_VERIFIED, Tutor
from study_cours import test_kind
from study_grades import SCALE
from study_sync import Sync

BOSS_DAYS = 2  # последние дни перед контрольной - пробная на время
FLAW_DAYS = 3  # перед ними - поиск ошибок, всё остальное время - пробелы
FRESH_DAYS = 7  # более давняя тренировка этап не закрывает


def to_points(value: float) -> float:
    """Вниз до десятой: 15.96 - это ещё не 16."""
    return math.floor(value * SCALE * 10 + 1e-6) / 10


def topic(
    node: dict[str, Any], methods: dict[str, str], taught: list[str], target: float
) -> dict[str, Any]:
    """Готовность понятия. methods - все его методы, taught - те, что были на уроках."""
    practised = {m: node["methods"][m] for m in methods if m in node["methods"]}
    values = {}
    for name in DIMENSIONS:
        seen = [node["dimensions"].get(name)]
        seen += [practised[m]["dimensions"].get(name) for m in taught if m in practised]
        known = [v for v in seen if v is not None]
        # Без оценки самого понятия измерение не проверено, как и в карте мастерства.
        values[name] = min(known) if node["dimensions"].get(name) is not None else None
    weakest = min(DIMENSIONS, key=lambda n: values[n] or 0.0) if node["dimensions"] else None
    raw = min(v or 0.0 for v in values.values())
    missing = [m for m in taught if not practised.get(m, {}).get("verified")]
    if not node["dimensions"]:
        reason = "not_started"
    elif node["recheck"]:
        reason = "recheck"
    elif node["calibration"]:
        reason = "school_grade"
    elif to_points(raw) < target:
        reason = "weak"
    elif node["verified_answers"] < MIN_VERIFIED:
        reason = "unproven"
    else:
        reason = "methods" if missing else None
    points = to_points(raw)
    if reason:
        points = min(points, max(0.0, target - 1))
    return {
        "points": points,
        "ready": reason is None,
        "reason": reason,
        "weakest": weakest,
        "dimensions": {n: None if v is None else to_points(v) for n, v in values.items()},
        "methods": [
            {
                "id": m,
                "name": name,
                "taught": m in taught,
                "points": to_points(min(practised[m]["dimensions"].values()))
                if m in practised
                else None,
                "verified": bool(practised.get(m, {}).get("verified")),
            }
            for m, name in methods.items()
        ],
    }


def summary(topics: list[dict[str, Any]], target: float) -> dict[str, Any]:
    """Среднее по темам, но цель достигнута, только если готова каждая."""
    if not topics:
        return {"points": None, "ready": False, "weakest": None, "dimensions": {}}
    ready = all(t["ready"] for t in topics)
    points = to_points(fmean(t["points"] for t in topics) / SCALE)
    means = {}
    for name in DIMENSIONS:
        known = [t["dimensions"][name] for t in topics]
        measured = any(v is not None for v in known)
        means[name] = to_points(fmean(v or 0.0 for v in known) / SCALE) if measured else None
    started = any(v is not None for v in means.values())
    return {
        "points": points if ready else min(points, max(0.0, target - 1)),
        "ready": ready,
        "weakest": min(DIMENSIONS, key=lambda n: means[n] or 0.0) if started else None,
        "dimensions": means,
    }


def phases(due: date, today: date) -> list[tuple[str, date, date]]:
    """Этапы отсчитываются от даты контрольной, поэтому план не сдвигается каждый день.

    Если времени мало, этапы делят один день: сначала пробелы, потом остальное.
    """
    last = due - timedelta(days=1)
    if last < today:
        return []
    boss = max(today, due - timedelta(days=BOSS_DAYS))
    flaw = max(today, due - timedelta(days=BOSS_DAYS + FLAW_DAYS))
    day = timedelta(days=1)
    return [
        ("gaps", today, max(today, flaw - day)),
        ("flaw_hunt", flaw, max(flaw, boss - day)),
        ("boss", boss, last),
    ]


class Readiness:
    def __init__(self, tutor: Tutor, sync: Sync):
        self.tutor, self.sync = tutor, sync
        self.subjects, self.graphs = tutor.subjects, tutor.graphs
        self.cours, self.grades = sync.cours, sync.grades

    @property
    def target(self) -> float:
        return self.subjects.catalog.target_grade

    def _topics(self, subject: str, covered: dict[str, dict[str, Any]]) -> list[dict[str, Any]]:
        result = []
        for concept, seen in covered.items():
            config = self.graphs.get(subject, concept)
            methods = {m: c.name for m, c in config.methods.items()}
            node = self.tutor.mastery.get(subject, concept)
            taught = [m for m in seen["methods"] if m in methods]
            result.append(
                {"concept": concept, "name": config.name}
                | topic(node, methods, taught, self.target)
                | {"lessons": len(seen["dates"]), "last_lesson": max(seen["dates"], default=None)}
            )
        return result

    def _left(self, subject: str, activity: str, topics: list[dict], today: date) -> list[str]:
        """Поиск ошибок нужен по каждой теме, пробная контрольная - хотя бы одна на уровне цели."""
        concepts = [t["concept"] for t in topics]
        log, since = self.tutor.log, today - timedelta(days=FRESH_DAYS)
        done = [
            a
            for a in log.load()["attempts"]
            if a["scope"] == subject
            and a["activity"] == activity
            and a["verified"]
            and datetime.fromisoformat(a["at"]).astimezone(log.zone).date() >= since
        ]
        if activity == "boss":
            return [] if any(a["quality"] * SCALE >= self.target for a in done) else concepts
        trained = {a["item"] for a in done}
        return [c for c in concepts if c not in trained]

    def _plan(self, subject: str, topics: list[dict], due: date, today: date) -> list[dict]:
        order = ("school_grade", "recheck", "weak", "not_started", "methods", "unproven")
        gaps = sorted(
            (t for t in topics if not t["ready"]),
            key=lambda t: (order.index(t["reason"]), t["points"]),
        )
        plan = []
        for name, start, end in phases(due, today) if topics else []:
            left = self._left(subject, name, topics, today)
            if name == "gaps":
                left = [t["concept"] for t in gaps]
            plan.append(
                {
                    "phase": name,
                    "from": start.isoformat(),
                    "to": end.isoformat(),
                    "status": "done" if not left else "today" if start <= today else "next",
                    "activity": "standard" if name == "gaps" else name,
                    "concepts": left,  # что осталось, важное первым
                }
            )
        return plan

    def _test(self, item: dict[str, Any], today: date) -> dict[str, Any]:
        subject, title = item["subject"], item["title"]
        due, kind = date.fromisoformat(item["due"]), test_kind(title)
        since = self.cours.last_test(subject, kind, today.isoformat())
        covered = self.cours.topics(subject, since, today.isoformat())
        named, methods = self.cours.match(subject, title, item["text"])
        scope = "cours"
        if named:  # учитель назвал темы: готовиться к ним, а не ко всему пройденному
            scope, taught = "announced", self.cours.topics(subject)
            covered = {c: taught.get(c, {"methods": [], "dates": []}) for c in named}
            for method in methods:
                concept, name = method.split(":")
                if concept in covered and name not in covered[concept]["methods"]:
                    covered[concept]["methods"].append(name)
        topics = self._topics(subject, covered)
        if not topics:
            scope = "unknown" if self.graphs.concepts.get(subject) else "no_graph"
        return {
            "id": item["id"],
            "subject": subject,
            "name": self.subjects.require(subject).name,
            "title": title,
            "kind": kind,
            "due": item["due"],
            "days_left": (due - today).days,
            "since": since,
            "scope": scope,
            **summary(topics, self.target),
            "topics": topics,
            "plan": self._plan(subject, topics, due, today),
        }

    def report(self) -> dict[str, Any]:
        today = self.tutor.log.today()
        state = self.sync.current()
        tests = [
            self._test(item, today)
            for item in state["items"]
            if item["kind"] == "test" and item["due"] and item["due"] >= today.isoformat()
        ]
        lessons = self.cours.lessons()
        subjects = []
        for subject in self.subjects.active():
            own = [x for x in lessons if x.subject == subject and x.status != "ignored"]
            covered = self.cours.topics(subject) if own else {}
            basis = "cours"
            if not covered and self.graphs.concepts.get(subject):
                basis = "practice"  # уроков нет: только то, чем ученик занимался здесь
                covered = {c: {"methods": [], "dates": []} for c in self.tutor.covered(subject)}
            if not own and not covered:
                continue
            topics = self._topics(subject, covered)
            subjects.append(
                {
                    "subject": subject,
                    "name": self.subjects.require(subject).name,
                    "basis": basis,
                    "lessons": len(own),
                    "unmapped": sum(x.status == "review" for x in own),
                    **summary(topics, self.target),
                    "mastered": sum(t["ready"] for t in topics),
                    "topics": topics,
                }
            )
        return {
            "target": self.target,
            "out_of": SCALE,
            "tests": tests,
            "subjects": subjects,
            "grades": self.grades.public(),
            # Лента или источник прочитаны не полностью: контрольных и тем может быть больше.
            "school": state["status"],
            "cours": state["cours"],
        }
