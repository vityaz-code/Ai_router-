"""Адаптивный движок отдела study: решения, подсказки, Flaw Hunt, рейды, карта и Boss Fight."""

import json
from datetime import timedelta

import pytest
import telemetry
from study_adaptive import ERROR_TAGS
from test_study import STEP, answer, grading, study  # noqa: F401

HINTED = STEP + "\n<hint>\nPense au signe\n</hint>"
EXAM = "<question>\nExercice 1\n</question>\n<expected>\nCORRIGE-SECRET\n</expected>"


def exam_grade(*scores):
    lines = "\n".join(f"{concept}: {score}" for concept, score in scores)
    return f"<scores>\n{lines}\n</scores>\n<feedback>\nCorrection\n</feedback>"


@pytest.fixture
def clock(monkeypatch):
    class Clock:
        time = telemetry.now()

        def forward(self, **delta):
            self.time += timedelta(**delta)

    instance = Clock()
    monkeypatch.setattr(telemetry, "now", lambda: instance.time)
    return instance


async def solve(hub, mock, score=1.0, step_text=STEP, blocks=None, answer_with=None, **body):
    """Один шаг и ответ на него."""
    mock.set(answer=step_text)
    step = (await hub.post("/step", **({"subject": "maths"} | body))).json()
    assert step["step_id"], step
    mock.set(answer=grading(score, **(blocks or {})))
    fields = {k: step[k] for k in ("subject", "concept", "step_id")} | (answer_with or {})
    response = await hub.post("/answer", **fields, answer="Réponse")
    assert response.status_code == 200, response.text
    return step, response.json()


def user_prompt(call):
    return json.dumps(call["body"]["messages"], ensure_ascii=False)


async def test_telemetry_drives_the_next_step(study, mock, clock):  # noqa: F811
    hub = study()
    mock.set(answer=STEP)
    step = (await hub.post("/step", subject="maths")).json()
    assert step["decision"] == {
        "format": "proof_first",
        "tier": 2,
        "error_tag": None,
        "tired": False,
    }
    clock.forward(seconds=90)
    mock.set(answer=grading(0.4, error_tag="calcul"))
    fields = {k: step[k] for k in ("subject", "concept", "step_id")}
    result = (await hub.post("/answer", **fields, answer="x", latency_ms=80_000)).json()
    assert result["error_tag"] == "calcul"
    assert result["engine"] == {
        "tier": 1,
        "attempts": 1,
        "hints": 0,
        "latency_ms": 80_000,
        "error_tags": {"calcul": 1.0},
    }

    mock.set(answer=STEP)
    step = (await hub.post("/step", subject="maths")).json()
    assert (step["decision"]["tier"], step["decision"]["error_tag"]) == (1, "calcul")
    assert step["decision"]["format"] == "counterexample"
    prompt = user_prompt(mock.calls()[1])
    assert "Palier : 1 sur 5" in prompt and "Erreur fréquente : calcul" in prompt

    shown = await hub.get("/telemetry")
    assert shown["streak_days"] == 1 and shown["fatigue"]["level"] == "ok"
    (attempt,) = shown["recent"]
    assert (attempt["latency_ms"], attempt["error_tag"], attempt["tier"]) == (80_000, "calcul", 2)
    maths = next(s for s in (await hub.get("/subjects"))["subjects"] if s["id"] == "maths")
    assert maths["concepts"][0]["engine"]["tier"] == 1


async def test_unknown_error_tag_is_ignored(study, mock):  # noqa: F811
    _, result = await solve(study(), mock, 0.6, blocks={"error_tag": "paresse"})
    assert result["error_tag"] is None and result["engine"]["error_tags"] == {}


async def test_hint_is_counted_by_the_server(study, mock):  # noqa: F811
    hub = study()
    mock.set(answer=HINTED)
    response = await hub.post("/step", subject="maths")
    step = response.json()
    assert step["hint_available"] and "Pense au signe" not in response.text
    fields = {k: step[k] for k in ("subject", "concept", "step_id")}
    assert (await hub.post("/hint", **(fields | {"step_id": "0" * 12}))).status_code == 409
    mock.set()
    hint = (await hub.post("/hint", **fields)).json()
    assert hint == {"hint": "Pense au signe", "verification": "verified"}
    assert mock.calls() == []  # квота не тратится
    mock.set(answer=grading(1.0))
    result = (await answer(hub, step)).json()
    assert set(result["dimensions"].values()) == {0.8}
    assert result["engine"]["hints"] == 1

    mock.set(answer=STEP)
    step = (await hub.post("/step", subject="maths")).json()
    assert not step["hint_available"]
    fields = {k: step[k] for k in ("subject", "concept", "step_id")}
    assert (await hub.post("/hint", **fields)).status_code == 404


async def test_unverified_hint_keeps_the_marker(study, mock):  # noqa: F811
    hub = study()
    mock.set({"gemini": "500"}, answer=HINTED)
    step = (await hub.post("/step", subject="maths")).json()
    fields = {k: step[k] for k in ("subject", "concept", "step_id")}
    hint = (await hub.post("/hint", **fields)).json()
    assert hint["verification"] == "[UNVERIFIED]" and "[UNVERIFIED]" in hint["hint"]


async def test_flaw_hunt(study, mock):  # noqa: F811
    hub = study()
    # Незнакомая тема начинается с диагностики, а не с поиска чужих ошибок
    step, _ = await solve(hub, mock, 0.6, activity="flaw_hunt", blocks={"error_tag": "calcul"})
    assert (step["activity"], step["mode"], step["error_tags"]) == ("standard", "diagnostic", None)

    mock.set(answer=STEP)
    response = await hub.post("/step", subject="maths", activity="flaw_hunt")
    step = response.json()
    assert (step["activity"], step["concept"]) == ("flaw_hunt", "calcul_litteral")
    assert step["error_tags"] == ERROR_TAGS
    assert step["decision"]["error_tag"] is None  # что искать, не подсказано
    calls = mock.calls()
    prompt = user_prompt(calls[1])
    planted = next(t for t in ERROR_TAGS if f"Erreur à glisser : {t} " in prompt)
    assert "намеренно" in json.dumps(calls[2]["body"], ensure_ascii=False)
    assert "намеренно" not in json.dumps(calls[0]["body"], ensure_ascii=False)

    fields = {k: step[k] for k in ("subject", "concept", "step_id")}
    wrong = next(t for t in ERROR_TAGS if t != planted)
    mock.set(answer=grading(1.0))
    result = (await hub.post("/answer", **fields, answer="x", error_tag=wrong)).json()
    assert result["flaw"] == {"planted": planted, "found": False}
    assert result["scores"]["transfert"] == 0.5 and result["scores"]["methode"] == 1.0

    mock.set(answer=STEP)
    step = (await hub.post("/step", subject="maths", activity="flaw_hunt")).json()
    prompt = user_prompt(mock.calls()[1])
    planted = next(t for t in ERROR_TAGS if f"Erreur à glisser : {t} " in prompt)
    fields = {k: step[k] for k in ("subject", "concept", "step_id")}
    mock.set(answer=grading(1.0))
    result = (await hub.post("/answer", **fields, answer="x", error_tag=planted)).json()
    assert result["flaw"]["found"] and result["scores"]["transfert"] == 1.0


async def test_raid_closes_gaps_one_by_one(study, mock):  # noqa: F811
    hub = study()
    mock.set()
    nothing = await hub.post("/step", subject="maths", activity="raid")
    assert nothing.json() == {"status": "no_gaps", "subject": "maths"}
    assert mock.calls() == []
    assert (
        await hub.post("/step", subject="maths", concept="equations", activity="raid")
    ).status_code == 422

    path = hub.data / "skills" / "maths" / "mastery.json"
    names = ("terminologie", "methode", "transfert", "redaction")
    data = {
        "calcul_litteral": {"dimensions": dict.fromkeys(names, 0.6), "verified_answers": 1},
        "equations": {
            "dimensions": dict.fromkeys(names, 0.9),
            "verified_answers": 2,
            "recheck": {"reason": "note 5/20", "since": "2026-12-01"},
        },
        "fonctions": {"dimensions": dict.fromkeys(names, 0.9), "verified_answers": 2},
    }
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data))
    step, result = await solve(hub, mock, 0.5, activity="raid")
    assert (step["concept"], step["activity"]) == ("equations", "raid")  # перепроверка важнее
    assert [t["concept"] for t in step["raid"]["targets"]] == ["equations", "calcul_litteral"]
    assert (result["raid"]["done"], result["raid"]["total"]) == (0, 2)  # слабый ответ не считается
    step, result = await solve(hub, mock, 0.9, activity="raid")
    assert (step["concept"], result["raid"]["done"]) == ("equations", 1)
    step, result = await solve(hub, mock, 0.9, activity="raid")
    assert (step["concept"], result["raid"]["done"]) == ("calcul_litteral", 2)
    assert hub.state.reserved() == 0


async def test_rest_guard_can_be_overridden(study, mock, clock):  # noqa: F811
    hub = study()
    for _ in range(10):
        await solve(hub, mock, 0.7)
        clock.forward(minutes=11)
    clock.forward(minutes=-11)
    assert (await hub.get("/telemetry"))["fatigue"]["level"] == "rest"
    mock.set(answer=STEP)
    assert (await hub.post("/step", subject="maths")).json()["status"] == "rest"
    assert mock.calls() == []
    step = (await hub.post("/step", subject="maths", ignore_fatigue=True)).json()
    assert step["decision"]["tired"] and step["decision"]["format"] == "drill"
    assert step["decision"]["tier"] == 1  # на ступень ниже обычного
    clock.forward(minutes=21)
    mock.set(answer=STEP)
    assert (await hub.post("/step", subject="maths")).json()["status"] == "step"


async def test_skill_tree_hides_what_is_far(study, mock):  # noqa: F811
    hub = study()
    tree = await hub.get("/tree/maths")
    states = {n["id"]: n["state"] for n in tree["nodes"]}
    assert states["calcul_litteral"] == "open"
    assert states["equations"] == "locked"
    assert "fonctions" not in states and tree["fog"] > 0
    equations = next(n for n in tree["nodes"] if n["id"] == "equations")
    assert (equations["missing"], equations["layer"]) == (["calcul_litteral"], 1)

    hub.master("maths", "calcul_litteral")
    nearer = await hub.get("/tree/maths")
    states = {n["id"]: n["state"] for n in nearer["nodes"]}
    assert (states["calcul_litteral"], states["equations"]) == ("closed", "open")
    assert states["fonctions"] == "locked" and nearer["fog"] < tree["fog"]
    assert (await hub.client.get("/tree/lang_es")).status_code == 404
    # Чужой предмет виден только строкой моста
    physics = await hub.get("/tree/physique_chimie")
    speed = next(n for n in physics["nodes"] if n["id"] == "vecteur_vitesse")
    assert speed["missing"] == ["maths:vecteurs >= 0.85"]


async def test_boss_fight(study, mock, clock):  # noqa: F811
    hub = study()
    mock.set(answer=EXAM)
    locked = (await hub.post("/boss", subject="maths")).json()
    assert (locked["status"], locked["ready"], locked["needed"]) == ("locked", 0, 2)
    assert mock.calls() == []

    hub.master("maths", "calcul_litteral", "equations")
    response = await hub.post("/boss", subject="maths")
    boss = response.json()
    assert (boss["status"], boss["seconds"], boss["seconds_left"]) == ("boss", 1440, 1440)
    assert "CORRIGE-SECRET" not in response.text
    clock.forward(minutes=10)
    mock.set()
    again = (await hub.post("/boss", subject="maths")).json()  # связь оборвалась: то же задание
    assert (again["boss_id"], again["seconds_left"]) == (boss["boss_id"], 840)
    assert mock.calls() == []
    assert "CORRIGE-SECRET" not in json.dumps(await hub.get("/telemetry"))

    fields = {"subject": "maths", "boss_id": boss["boss_id"], "answer": "Copie"}
    mock.set(answer=exam_grade(("calcul_litteral", 1.0)))
    assert (await hub.post("/boss/answer", **fields)).status_code == 502  # оценены не все
    mock.set(answer=exam_grade(("calcul_litteral", 1.0), ("equations", 0.4)))
    result = (await hub.post("/boss/answer", **fields)).json()
    assert (result["points"], result["on_time"], result["defeated"]) == (14.0, True, False)
    assert result["recheck"] == ["equations"]
    assert (await hub.post("/boss/answer", **fields)).status_code == 409
    assert "Devoir surveillé : 14.0/20" in hub.diary("maths", "calcul_litteral")

    # Проваленная тема стала целью рейда
    mock.set(answer=STEP)
    raid = (await hub.post("/step", subject="maths", activity="raid")).json()
    assert raid["concept"] == "equations"
    assert hub.state.reserved() == 0


@pytest.mark.parametrize("minutes, defeated", [(24, True), (26, False)])
async def test_late_exam_is_graded_but_not_won(study, mock, clock, minutes, defeated):  # noqa: F811
    hub = study()
    hub.master("maths", "calcul_litteral", "equations")
    mock.set(answer=EXAM)
    boss = (await hub.post("/boss", subject="maths")).json()
    clock.forward(minutes=minutes)
    mock.set(answer=exam_grade(("calcul_litteral", 0.9), ("equations", 0.9)))
    fields = {"subject": "maths", "boss_id": boss["boss_id"], "answer": "Copie"}
    result = (await hub.post("/boss/answer", **fields)).json()
    assert (result["points"], result["on_time"], result["defeated"]) == (18.0, defeated, defeated)


async def test_unverified_exam_changes_no_plan(study, mock):  # noqa: F811
    hub = study()
    hub.master("maths", "calcul_litteral", "equations")
    mock.set({"gemini": "500"}, answer=EXAM)
    boss = (await hub.post("/boss", subject="maths")).json()
    assert boss["verification"] == "[UNVERIFIED]"
    mock.set(answer=exam_grade(("calcul_litteral", 1.0), ("equations", 0.1)))
    fields = {"subject": "maths", "boss_id": boss["boss_id"], "answer": "Copie"}
    result = (await hub.post("/boss/answer", **fields)).json()
    assert result["verification"] == "[UNVERIFIED]" and "[UNVERIFIED]" in result["feedback"]
    assert (result["defeated"], result["recheck"]) == (False, [])


async def test_disputed_exam_is_not_started(study, mock):  # noqa: F811
    hub = study()
    hub.master("maths", "calcul_litteral", "equations")
    mock.set(answer=EXAM, verdict="VERDICT: ISSUES\n- barème faux")
    assert (await hub.post("/boss", subject="maths")).json()["status"] == "disputed"
    mock.set(answer=EXAM)
    boss = (await hub.post("/boss", subject="maths")).json()
    mock.set(answer=exam_grade(("calcul_litteral", 1), ("equations", 1)), verdict="VERDICT: ISSUES")
    fields = {"subject": "maths", "boss_id": boss["boss_id"], "answer": "Copie"}
    assert (await hub.post("/boss/answer", **fields)).json()["status"] == "disputed"
    mock.set(answer=exam_grade(("calcul_litteral", 1), ("equations", 1)))
    assert (await hub.post("/boss/answer", **fields)).json()["defeated"] is True
