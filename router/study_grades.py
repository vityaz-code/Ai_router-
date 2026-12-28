"""Калибровка по школьным оценкам: оценка ниже цели -> потерянные баллы -> типы ошибок и практика.

Оценки приходят из PRONOTE и Classroom или записываются вручную, с причиной потерь или словами
учителя. Причину никто не угадывает молча: basis показывает, откуда она взялась. Каждая оценка
применяется один раз, при уточнении прежнее действие снимается.
"""

import re
from datetime import date, timedelta
from typing import Any

from fastapi import HTTPException
from study_adaptive import ERROR_TAGS, Graphs, Mastery
from study_connectors import short_id
from study_cours import Cours, test_kind
from study_subjects import Subjects, normalize
from telemetry import ALPHA, TAG_FLOOR, read_json, write_json

SCALE = 20
PROOFS = 2  # столько проверенных ответов на уровне цели снимают калибровку
TAG_POINTS = 4  # потерянные 4 балла весят как одна ошибка в занятии
RECENT_DAYS = 45  # старые оценки ничего не говорят о том, что ученик умеет сейчас
SAME_TEST_DAYS = 7  # ручная запись и та же оценка из PRONOTE
MAX_INFERRED = 3
MAX_SHOWN = 20

# Какое измерение страдает от ошибки этого типа.
TAG_DIMENSION = {
    "hypothese": "methode",
    "methode": "methode",
    "calcul": "methode",
    "definition": "terminologie",
    "lecture": "transfert",
    "logique": "redaction",
    "redaction": "redaction",
}
FEEDBACK = {
    "hypothese": r"hypotheses?|conditions? d application|domaine de definition",
    "methode": r"methodes?|methodologie|demarche|etapes? manquantes?",
    "definition": r"definitions?(?<!domaine de definition)|vocabulaire|notations?"
    r"|(?:cours|lecon) (?:pas |non |mal )?(?:su|sue|appris|apprise|connu|connue)"
    r"|apprendre (?:le|la|ton|ta|votre) (?:cours|lecon)",
    "logique": r"logique|raisonnements?|demonstrations?|contradictions?",
    "calcul": r"calculs?(?! litteral| integral)|signes?|unites?|arrondis?",
    "lecture": r"consignes?|enonces?|hors sujet|mal lu",
    "redaction": r"redaction|redige\w*|justifi\w+|presentation|soin",
}  # fmt: skip
PRAISE = re.compile(
    r"\b(bien|bonn?e?s?|excellent\w*|solides?|parfait\w*|maitrise\w*|clair\w*|soignee?s?)\b"
)
NOT_PRAISE = re.compile(r"\b(pas|non|peu|manque|insuffisant\w*|mal)\b")


def read_feedback(text: str) -> list[str]:
    """Типы ошибок из слов учителя. Похвала пропускается: "bonne rédaction, erreurs de calcul"."""
    found = []
    for part in re.split(r"[.,;:!?\n]|\bmais\b", text, flags=re.IGNORECASE):
        flat = normalize(part)
        if PRAISE.search(flat) and not NOT_PRAISE.search(flat):
            continue
        found += [tag for tag, words in FEEDBACK.items() if re.search(rf"\b(?:{words})\b", flat)]
    return [tag for tag in ERROR_TAGS if tag in found]


class Grades:
    """/data/sync/grades.json. Методы без await: чтение-изменение-запись не пересекаются."""

    def __init__(self, subjects: Subjects, graphs: Graphs, mastery: Mastery, cours: Cours):
        self.subjects, self.graphs = subjects, graphs
        self.mastery, self.cours = mastery, cours

    @property
    def target(self) -> float:
        return self.subjects.catalog.target_grade

    def _load(self) -> dict[str, dict[str, Any]]:
        return read_json(self.subjects.data / "sync" / "grades.json", "sync/grades.json")

    def _save(self, data: dict[str, dict[str, Any]]) -> None:
        folder = self.subjects.data / "sync"
        folder.mkdir(parents=True, exist_ok=True)
        write_json(folder / "grades.json", data)

    def public(self) -> list[dict[str, Any]]:
        entries = sorted(self._load().values(), key=lambda e: e["date"], reverse=True)
        return [self._shown(entry) for entry in entries[:MAX_SHOWN]]

    @staticmethod
    def _shown(entry: dict[str, Any]) -> dict[str, Any]:
        return {k: v for k, v in entry.items() if k not in {"pulled", "alias"}}

    # --- откуда берётся оценка ---

    def from_school(self, item: dict[str, Any], concepts: list[str]) -> None:
        """Оценка из синхронизации. concepts - из названия или решения по карантину."""
        if item["grade"] is None or not item["out_of"]:
            return
        data = self._load()
        day = item["published"] or date.today().isoformat()
        points = item["grade"] * SCALE / item["out_of"]
        entry = next((e for e in data.values() if item["id"] in (e["id"], e.get("alias"))), None)
        if entry is None:
            oldest = (date.today() - timedelta(days=RECENT_DAYS)).isoformat()
            if points >= self.target or day < oldest:
                return
            if twin := self._twin(data, item["subject"], points, day):
                twin["alias"] = item["id"]
                self._save(data)
                return
            entry = {
                "id": item["id"], "subject": item["subject"], "title": item["title"],
                "source": "school", "date": day, "concepts": [], "scope": "unknown",
                "losses": {}, "basis": "none", "feedback": None, "pulled": {},
            }  # fmt: skip
        elif entry["subject"] == item["subject"] and entry["points"] == round(points, 2):
            if (
                entry["scope"] == "manual"
                or entry["concepts"]
                and concepts in ([], entry["concepts"])
            ):
                return  # уже учтено; без темы - ищется заново: урок мог появиться позже
        self._undo(entry)
        entry |= {"subject": item["subject"], "grade": item["grade"], "out_of": item["out_of"]}
        entry["points"] = round(points, 2)
        if entry["scope"] != "manual":
            entry["concepts"], entry["scope"] = concepts, "title" if concepts else "unknown"
            if not concepts:
                self._infer(entry)
        self._apply(entry)
        data[entry["id"]] = entry
        self._save(data)

    @staticmethod
    def _twin(data: dict, subject: str, points: float, day: str) -> dict[str, Any] | None:
        """Эту оценку ученик уже записал сам."""
        for entry in data.values():
            near = abs((date.fromisoformat(entry["date"]) - date.fromisoformat(day)).days)
            same = entry["subject"] == subject and entry["points"] == round(points, 2)
            if (
                entry["source"] == "manual"
                and same
                and near <= SAME_TEST_DAYS
                and not entry.get("alias")
            ):
                return entry
        return None

    def _infer(self, entry: dict[str, Any]) -> None:
        """ "3ème devoir" темы не называет: тогда это пройденное между двумя контрольными."""
        kind, day = test_kind(entry["title"]), entry["date"]
        after = self.cours.last_test(entry["subject"], kind, day)
        concepts = list(self.cours.topics(entry["subject"], after, day))
        if 0 < len(concepts) <= MAX_INFERRED:
            entry["concepts"], entry["scope"] = concepts, "cours"

    def log(
        self,
        *,
        entry_id: str | None,
        subject: str | None,
        title: str,
        grade: float | None,
        out_of: float,
        day: date | None,
        concepts: list[str],
        losses: dict[str, float],
        feedback: str | None,
    ) -> dict[str, Any]:
        """Новая оценка или уточнение прежней (entry_id): что сняли и за какие темы."""
        data = self._load()
        if entry_id:
            if entry_id not in data:
                raise HTTPException(404, "grade not found")
            entry = data[entry_id]
        else:
            self.subjects.require(subject)
            day = day or date.today()
            number = f"{subject}\0{title}\0{day}\0{grade}\0{out_of}"
            entry = data.get(short_id(number)) or {
                "id": short_id(number), "subject": subject, "title": title, "source": "manual",
                "date": day.isoformat(), "concepts": [], "scope": "unknown", "losses": {},
                "basis": "none", "feedback": None, "pulled": {}, "grade": grade, "out_of": out_of,
                "points": round(grade * SCALE / out_of, 2),
            }  # fmt: skip
        for concept in concepts:
            self.graphs.get(entry["subject"], concept)
        scale = SCALE / entry["out_of"]
        if sum(losses.values()) * scale > SCALE - entry["points"] + 0.01:
            raise HTTPException(422, "losses exceed the points lost in this grade")
        self._undo(entry)
        if concepts:
            entry["concepts"], entry["scope"] = concepts, "manual"
        elif not entry["concepts"]:
            found = self.graphs.match(entry["subject"], entry["title"])
            entry["concepts"], entry["scope"] = found, "title" if found else "unknown"
            if not found:
                self._infer(entry)
        if losses:
            entry["losses"] = {t: round(p * scale, 2) for t, p in losses.items() if p > 0}
            entry["basis"] = "teacher"
        if feedback:
            entry["feedback"] = feedback
        self._apply(entry)
        if entry["points"] < self.subjects.catalog.low_grade_ratio * SCALE:
            score = f"note {entry['grade']:g}/{entry['out_of']:g} : {entry['title']}"
            for concept in entry["concepts"]:
                self.mastery.mark_recheck(entry["subject"], concept, score)
        data[entry["id"]] = entry
        self._save(data)
        return self._shown(entry)

    # --- действие ---

    def _losses(self, entry: dict[str, Any]) -> None:
        """Причина потерь: баллы от человека, слова учителя, прежние ошибки ученика, ничего."""
        if entry["basis"] == "teacher":
            return
        lost = SCALE - entry["points"]
        weights: dict[str, float] = {}
        basis = "none"
        if entry["feedback"]:
            weights, basis = dict.fromkeys(read_feedback(entry["feedback"]), 1.0), "feedback"
        if not weights:
            for concept in entry["concepts"]:
                tags = self.mastery.get(entry["subject"], concept)["engine"]["error_tags"]
                for tag, weight in tags.items():
                    weights[tag] = weights.get(tag, 0) + weight
            basis = "history" if weights else "none"
        total = sum(weights.values())
        entry["losses"] = {t: round(lost * w / total, 2) for t, w in weights.items()}
        entry["basis"] = basis

    def _apply(self, entry: dict[str, Any]) -> None:
        self._losses(entry)
        if entry["points"] >= self.target:
            return
        ratio = entry["points"] / SCALE
        # Предположение по прежним ошибкам поднимает их вес, но измерения не снижает.
        certain = entry["basis"] in {"teacher", "feedback"}
        for concept in entry["concepts"]:
            node = self.mastery.get(entry["subject"], concept)
            tags = node["engine"]["error_tags"]
            pulled = entry["pulled"].setdefault(concept, [])
            for tag, lost in entry["losses"].items():
                tags[tag] = round(tags.get(tag, 0) + lost / TAG_POINTS, 3)
                dimension = TAG_DIMENSION[tag]
                old = node["dimensions"].get(dimension)
                if certain and old is not None and old > ratio and dimension not in pulled:
                    node["dimensions"][dimension] = round(old + ALPHA * (ratio - old), 3)
                    pulled.append(dimension)
            node["calibration"] = {
                "grade_id": entry["id"],
                "points": entry["points"],
                "title": entry["title"],
                "date": entry["date"],
                "left": PROOFS,
            }
            self.mastery.save(entry["subject"], concept, node)

    def _undo(self, entry: dict[str, Any]) -> None:
        if entry.get("points", SCALE) >= self.target:
            return
        for concept in entry["concepts"]:
            if concept not in self.graphs.concepts.get(entry["subject"], {}):
                continue
            node = self.mastery.get(entry["subject"], concept)
            tags = node["engine"]["error_tags"]
            for tag, lost in entry["losses"].items():
                if tag in tags:
                    tags[tag] = round(tags[tag] - lost / TAG_POINTS, 3)
                    if tags[tag] < TAG_FLOOR:
                        del tags[tag]
            if (node["calibration"] or {}).get("grade_id") == entry["id"]:
                node["calibration"] = None
            self.mastery.save(entry["subject"], concept, node)
