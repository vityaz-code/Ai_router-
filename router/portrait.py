"""Портрет ученика: школа, подготовка к вузу и языки рядом.

Единственное место, где треки видны вместе, и только на чтение: языки по-прежнему ничего не знают
о школе, а школа о языках. Моделей здесь нет, квота не тратится. Запись одна - выбранный вуз.
"""

from statistics import fmean
from typing import Annotated, Any

import gaps
from facts import MARKER
from fastapi import APIRouter, HTTPException
from languages import DIMENSIONS as LANGUAGE_DIMENSIONS
from languages import LanguageTutor
from metering import DEPENDENCIES
from pydantic import StringConstraints
from settings import StrictModel
from study_adaptive import DIMENSIONS
from study_readiness import Readiness
from telemetry import read_json, write_json
from universities import ID, LEVELS, Catalog, University, check, trust
from workspaces import plain_folder


class Portrait:
    def __init__(
        self,
        readiness: Readiness,
        languages: LanguageTutor,
        levels: dict[str, str],
        catalog: Catalog,
    ):
        """levels: язык -> CEFR, на котором идёт курс. Это уровень материала, а не ученика."""
        self.readiness, self.languages, self.levels = readiness, languages, levels
        self.subjects = readiness.subjects
        self.targets = catalog.load()
        check(
            self.targets,
            self.subjects.catalog.subjects,
            dict.fromkeys(languages.packs, LANGUAGE_DIMENSIONS),
        )

    # --- выбранный вуз ---

    def _path(self):
        return plain_folder(self.subjects.data / "portrait") / "target.json"

    def selected(self) -> str | None:
        """Цель, убранная из каталога, больше не выбрана."""
        chosen = read_json(self._path(), "university target").get("target")
        return chosen if chosen in self.targets else None

    def select(self, target: str | None) -> None:
        if target is not None and target not in self.targets:
            raise HTTPException(404, f"unknown university: {target}")
        write_json(self._path(), {"target": target})

    # --- школа ---

    def _concept(self, subject: str, topic: dict[str, Any], due: str | None) -> dict[str, Any]:
        mastery, today = self.readiness.tutor.mastery, self.readiness.tutor.log.today()
        node = mastery.get(subject, topic["concept"])
        proof, doubt = gaps.proof_of(node), bool(node["recheck"] or node["calibration"])
        days = self.subjects.catalog.review_days
        dimensions = [
            gaps.dimension(
                name,
                node["dimensions"].get(name),
                proof,
                overdue=gaps.expired(proof.get(name, {}).get("last"), today, days),
                doubt=doubt,
            )
            for name in DIMENSIONS
        ]
        return gaps.unit(topic["concept"], topic["name"], dimensions, test_due=due)

    def school(self, report: dict[str, Any]) -> list[dict[str, Any]]:
        """Темы из le cours и ближайших контрольных. Темы контрольных идут первыми."""
        result = []
        for entry in report["subjects"]:
            subject = entry["subject"]
            topics = {t["concept"]: t for t in entry["topics"]}
            due: dict[str, str] = {}
            for test in sorted((t for t in report["tests"] if t["subject"] == subject), key=_due):
                for topic in test["topics"]:
                    topics.setdefault(topic["concept"], topic)
                    due.setdefault(topic["concept"], test["due"])
            units = [self._concept(subject, t, due.get(c)) for c, t in topics.items()]
            # sorted устойчив: внутри контрольной остаётся порядок важности пробелов.
            ranked = sorted(gaps.rank(units), key=lambda u: u["test_due"] or "9999")
            result.append(
                {
                    "subject": subject,
                    "name": entry["name"],
                    "points": entry["points"],
                    "ready": entry["ready"],
                    "topics": len(units),
                    "counts": gaps.counts(units),
                    "gaps": ranked,
                }
            )
        return result

    # --- языки ---

    def language(self, code: str, need: dict[str, Any] | None) -> dict[str, Any]:
        """Портрет языка. need - требование выбранного вуза по этому языку."""
        pack, units = self.languages.packs[code], self.languages.gap_units(code)
        goals = (need or {}).get("dimensions") or {}
        dimensions: list[dict[str, Any]] = []
        for name in LANGUAGE_DIMENSIONS:
            cells = [next(d for d in u["dimensions"] if d["name"] == name) for u in units]
            seen = [c for c in cells if c["score"] is not None]
            goal = goals.get(name, gaps.GOAL)
            score = round(fmean(c["score"] for c in seen), 3) if seen else None
            verified = sum(c["verified"] for c in cells)
            stale = any(c["gap"] == "stale_high" for c in cells)
            dates = [c["last_verified"] for c in cells if c["last_verified"]]
            dimensions.append(
                {
                    "name": name,
                    "score": score,
                    "verified": verified,
                    "last_verified": max(dates, default=None),
                    "goal": goal,
                    "gap": gaps.detect(score, verified, goal=goal, overdue=stale),
                }
            )
        required = (need or {}).get("level")
        course = self.levels[code]
        return {
            "language": code,
            "name": pack.name,
            "course_level": course,
            "required_level": required,
            "level_gap": level_gap(course, required),
            "goal_source": "catalog" if goals else "default",
            "started": sum(any(d["score"] is not None for d in u["dimensions"]) for u in units),
            "total": len(units),
            "dimensions": dimensions,
            "counts": gaps.counts(units),
            "gaps": gaps.rank(units),
        }

    # --- вуз ---

    def _need(self, target: University, need, school: dict, languages: dict) -> dict[str, Any]:
        """status: met, gap, no_data или manual. met - по занятиям здесь, а не решение вуза."""
        shown = {
            "id": need.id,
            "kind": need.kind,
            "text": need.text,
            **trust(need.source, target.intake, self.readiness.tutor.log.today()),
        }
        if need.kind == "manual":
            return shown | {"status": "manual"}
        if need.kind == "subject":
            entry = school.get(need.subject)
            points = entry and entry["points"]
            goal = need.minimum or self.readiness.target
            status = "no_data" if points is None else "met" if points >= goal else "gap"
            return shown | {
                "status": status,
                "subject": need.subject,
                "name": self.subjects.require(need.subject).name,
                "points": points,
                "goal": goal,
                "goal_source": "catalog" if need.minimum else "own_target",
                "lacks": None if points is None else max(0.0, round(goal - points, 1)),
            }
        profile = languages[need.language]
        open_gaps = [d["name"] for d in profile["dimensions"] if d["gap"]]
        unfinished = profile["level_gap"] or open_gaps or profile["started"] < profile["total"]
        status = "no_data" if not profile["started"] else "gap" if unfinished else "met"
        return shown | {
            "status": status,
            "language": need.language,
            "name": profile["name"],
            "level": need.level,
            "course_level": profile["course_level"],
            "level_gap": profile["level_gap"],
            "weak_dimensions": open_gaps,
        }

    def report(self) -> dict[str, Any]:
        selected = self.selected()
        target = self.targets.get(selected)
        wanted = target.requirements if target else []
        needs = {r.language: r.model_dump() for r in wanted if r.language}
        languages = {code: self.language(code, needs.get(code)) for code in self.languages.packs}
        readiness = self.readiness.report()
        school = self.school(readiness)
        by_subject = {entry["subject"]: entry for entry in school}
        requirements = [self._need(target, need, by_subject, languages) for need in wanted]
        statuses = [r["status"] for r in requirements]
        return {
            "school": {"target": readiness["target"], "subjects": school},
            "universities": {
                "selected": selected,
                "catalog": [
                    {
                        "id": target_id,
                        "name": entry.name,
                        "country": entry.country,
                        "programme": entry.programme,
                        "intake": entry.intake,
                    }
                    for target_id, entry in self.targets.items()
                ],
                "requirements": requirements,
                "summary": {s: statuses.count(s) for s in ("met", "gap", "no_data", "manual")}
                | {"unverified": sum(r["verification"] == MARKER for r in requirements)},
            },
            "languages": list(languages.values()),
        }


def level_gap(course: str, required: str | None) -> int | None:
    """Ступеней CEFR между курсом и требованием. None - вуз не выбран или уровень не назвал."""
    return max(0, LEVELS.index(required) - LEVELS.index(course)) if required else None


def _due(test: dict[str, Any]) -> str:
    return test["due"]


class TargetRequest(StrictModel):
    # Телефон поле с null не присылает, поэтому пустой запрос тоже значит «без вуза».
    target: Annotated[str, StringConstraints(pattern=f"^{ID.pattern}$")] | None = None


def portrait_router(portrait: Portrait) -> APIRouter:
    router = APIRouter(dependencies=DEPENDENCIES)

    @router.get("/v1/study/portrait")
    async def show():
        return portrait.report()

    @router.post("/v1/study/portrait/target")
    async def choose(body: TargetRequest):
        portrait.select(body.target)
        return portrait.report()

    return router
