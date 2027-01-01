"""Языковой трек: изоляция от школы, i+1, повторение по ошибкам, [UNVERIFIED], под-лимит."""

import ast
import json
import re
from datetime import timedelta
from zoneinfo import ZoneInfo

import pytest
import telemetry
import yaml
from conftest import ROOT, write_quotas
from languages import CODES, Memory, load_packs, shuffled
from settings import Quotas
from study_subjects import Subjects
from test_study import homework, study  # noqa: F401
from test_study_modes import clock  # noqa: F401

STEP = """<explanation>
Конструкция
</explanation>
<question>
Скажи, чего хочешь
</question>
<expected>
ОБРАЗЕЦ-СЕКРЕТ
</expected>
<hint>
Начни с quiero
</hint>"""


def grade(score, **blocks):
    lines = "\n".join(f"{name}: {score}" for name in ("exactitude", "usage", "production"))
    blocks = {"scores": lines, "feedback": "Хорошо", **blocks}
    return "\n".join(f"<{tag}>\n{text}\n</{tag}>" for tag, text in blocks.items())


async def turn(hub, mock, code, score=1.0, step_text=STEP, blocks=None, **body):
    mock.set(answer=step_text)
    step = (await hub.post("/languages/step", language=code, **body)).json()
    assert step.get("step_id"), step
    mock.set(answer=grade(score, **(blocks or {})))
    fields = {k: step[k] for k in ("language", "item", "step_id")}
    response = await hub.post("/languages/answer", **fields, answer="Quiero agua")
    assert response.status_code == 200, response.text
    return step, response.json()


async def overview(hub, code):
    languages = (await hub.get("/languages"))["languages"]
    return next(entry for entry in languages if entry["id"] == code)


# --- изоляция ---


@pytest.mark.parametrize("module", ["languages", "language_feed", "skills", "video_search", "gaps", "srs"])
def test_module_does_not_know_the_school(module):
    tree = ast.parse((ROOT / "router" / f"{module}.py").read_text())
    names = {
        alias if isinstance(node, ast.ImportFrom) else alias
        for node in ast.walk(tree)
        if isinstance(node, (ast.Import, ast.ImportFrom))
        for alias in [getattr(node, "module", None), *(a.name for a in node.names)]
    }
    assert not names & {
        "portrait", "universities", "study_readiness", "study_cours",
        "study_sync", "study_connectors", "study_subjects", "study_modes", "Subjects", "Graphs",
        "Mastery", "Tutor", "Sync",
    }  # fmt: skip


async def test_languages_and_school_never_meet(study, mock):  # noqa: F811
    hub = study()
    school = homework(title="DM espagnol", text="querer ser_presentarse ШКОЛА-СЕКРЕТ")
    await hub.sync(pronote=[school])
    hub.master("maths", "calcul_litteral")

    def snapshot():
        roots = ("skills", "materials", "quarantine", "sync")
        files = [p for r in roots for p in (hub.data / r).rglob("*") if p.is_file()]
        return {p: p.read_bytes() for p in files}

    before, subjects = snapshot(), await hub.get("/subjects")
    mock.set(answer=STEP)
    step = (await hub.post("/languages/step", language="es")).json()
    sent = json.dumps(mock.calls(), ensure_ascii=False)
    assert "ШКОЛА-СЕКРЕТ" not in sent and "Éduscol" not in sent and "calcul" not in sent.lower()
    mock.set(answer=grade(0.4, error_tag="temps"))
    fields = {k: step[k] for k in ("language", "item", "step_id")}
    await hub.post("/languages/answer", **fields, answer="x")
    assert snapshot() == before and await hub.get("/subjects") == subjects
    assert (await hub.get("/telemetry"))["recent"] == []  # и журнал школы пуст
    assert [p.name for p in (hub.data / "diaries").iterdir()] == ["lang_es"]
    assert (hub.data / "srs" / "lang_es.json").exists()

    # Через школьное API языковых данных не достать
    assert (await hub.client.get("/diaries/lang_es/ser_presentarse")).status_code == 404
    assert (await hub.post("/step", subject="lang_es")).status_code == 404
    assert (await hub.post("/boss", subject="lang_es")).status_code == 404
    text = (await hub.client.get("/languages/diaries/es/ser_presentarse")).text
    assert "Matière: lang_es" in text and "ОБРАЗЕЦ-СЕКРЕТ" not in text


async def test_languages_do_not_mix_with_each_other(study, mock):  # noqa: F811
    hub = study()
    await turn(hub, mock, "es", 0.4, blocks={"corrections": "yo querer => yo quiero"})
    assert (await overview(hub, "es"))["errors_total"] == 1
    assert (await overview(hub, "fr"))["errors_total"] == 0
    source = hub.data / "diaries" / "lang_es" / "ser_presentarse.md"
    target = hub.data / "diaries" / "lang_fr"
    target.mkdir()
    (target / "on_nous.md").write_text(source.read_text())
    assert (await hub.client.get("/languages/diaries/fr/on_nous")).status_code == 409
    (target / "on_nous.md").unlink()
    target.rmdir()
    target.symlink_to(source.parent)
    response = await hub.post("/languages/step", language="fr")
    assert response.status_code == 400


async def test_bad_names(study):  # noqa: F811
    hub = study()
    for code in ("de", "../es", "lang_es", ""):
        assert (await hub.post("/languages/step", language=code)).status_code == 422
        assert (await hub.client.get(f"/languages/diaries/{code}/hay")).status_code in (404, 422)
    assert (await hub.post("/languages/step", language="es", item="../x")).status_code == 422
    assert (await hub.post("/languages/step", language="es", item="unknown")).status_code == 404
    assert (await hub.post("/languages/step", language="es", format="shadowing")).status_code == 422
    headers = {"X-Department": "coding"}
    assert (await hub.client.get("/languages", headers=headers)).status_code == 403


def test_school_catalog_cannot_take_a_language_folder(tmp_path):
    raw = yaml.safe_load((ROOT / "config" / "study_subjects.yaml").read_text())
    raw["subjects"]["lang_es"] = raw["subjects"]["espagnol"]
    path = tmp_path / "subjects.yaml"
    path.write_text(yaml.safe_dump(raw))
    with pytest.raises(RuntimeError, match="reserved"):
        Subjects(path, tmp_path)


# --- выбор шага ---


async def test_new_material_is_i_plus_one(study, mock):  # noqa: F811
    hub = study()
    step, _ = await turn(hub, mock, "es")
    assert (step["item"], step["kind"], step["locale"]) == ("ser_presentarse", "new", "es-ES")
    step, _ = await turn(hub, mock, "es", 0.4)
    assert step["item"] == "querer"
    # Знакомое названо модели, ещё не освоенное - нет
    mock.set(answer=STEP)
    step = (await hub.post("/languages/step", language="es", item="tener_que")).json()
    assert step["item"] == "querer"  # tener_que стоит на tener, а тот - на querer
    prompt = mock.calls()[0]["body"]["messages"][0]["content"]
    text = json.dumps(prompt, ensure_ascii=False)
    assert "Уже знает: Soy… / Me llamo…\\n" in text and "Hay…" not in text


async def test_daily_limit_of_new_items_and_review(study, mock, clock):  # noqa: F811
    hub = study()
    for _ in range(3):
        step, _ = await turn(hub, mock, "es")
        assert step["kind"] == "new"
    mock.set(answer=STEP)
    done = (await hub.post("/languages/step", language="es")).json()
    here = clock.time.astimezone(ZoneInfo("Europe/Paris"))  # день ученика, а не UTC
    tomorrow = (here + timedelta(days=1)).date().isoformat()
    assert (done["status"], done["next_due"]) == ("done_today", tomorrow)
    assert mock.calls() == []
    clock.forward(days=1)
    step, result = await turn(hub, mock, "es")
    assert (step["item"], step["kind"]) == ("ser_presentarse", "due")
    assert result["srs"]["interval"] == 2 and result["closed"] is True


async def test_errors_come_back_first_in_english(study, mock, clock):  # noqa: F811
    hub = study()
    blocks = {
        "error_tag": "temps",
        "corrections": "I have seen him yesterday => I saw him yesterday",
    }
    _, result = await turn(hub, mock, "en", 0.7, blocks=blocks)
    assert result["corrections"] == [
        {"wrong": "I have seen him yesterday", "right": "I saw him yesterday"}
    ]
    clock.forward(days=1)
    before = json.loads((hub.data / "srs" / "lang_en.json").read_text())["items"]
    step, _ = await turn(hub, mock, "en", 0.9)
    assert (step["kind"], step["decision"]["format"]) == ("error", "error_review")
    assert step["decision"]["error_tag"] == "temps"
    state = json.loads((hub.data / "srs" / "lang_en.json").read_text())
    (card,) = state["cards"].values()
    assert card["srs"]["reps"] == 1
    # Повтор ошибки не сдвигает расписание самой темы
    assert state["items"]["past_story"]["srs"] == before["past_story"]["srs"]
    # Та же ошибка снова: карточка одна, срок и счётчик обновлены
    await turn(hub, mock, "en", 0.4, blocks=blocks, item="past_story")
    state = json.loads((hub.data / "srs" / "lang_en.json").read_text())
    (card,) = state["cards"].values()
    assert (card["srs"]["reps"], card["srs"]["lapses"]) == (0, 1)
    # Четыре удачных повтора снимают карточку
    for _ in range(4):
        due = (await overview(hub, "en"))["errors_total"]
        assert due == 1
        clock.forward(days=60)
        step, _ = await turn(hub, mock, "en")
        assert step["kind"] == "error"
    assert (await overview(hub, "en"))["errors_total"] == 0


async def test_languages_differ(study, mock):  # noqa: F811
    hub = study()
    tokens = STEP + "\n<tokens>\nquiero / un / café / por / favor\n</tokens>"
    mock.set(answer=tokens)
    step = (await hub.post("/languages/step", language="es", format="assembly")).json()
    assert sorted(step["tokens"]) == sorted(["quiero", "un", "café", "por", "favor"])
    assert step["tokens"] != ["quiero", "un", "café", "por", "favor"]

    variants = "разговорный | C'est pas terrible | мягче, чем «nul»\nбитая строка"
    _, result = await turn(hub, mock, "fr", blocks={"variants": variants})
    assert result["variants"] == [
        {"register": "разговорный", "text": "C'est pas terrible", "nuance": "мягче, чем «nul»"}
    ]
    prompt = json.dumps(mock.calls()[0]["body"], ensure_ascii=False)
    assert "Варианты: да" in prompt and "Язык объяснений: français" in prompt

    shadow = STEP + "\n<speak>\nI figured it out.\n</speak>"
    mock.set(answer=shadow)
    step = (await hub.post("/languages/step", language="en", format="shadowing")).json()
    assert (step["speak"], step["locale"]) == ("I figured it out.", "en-US")

    # В другом формате эти блоки выдали бы ответ, даже если модель их прислала
    mock.set(answer=shadow + "\n<tokens>\nI / figured / it / out\n</tokens>")
    step = (await hub.post("/languages/step", language="en", format="output_loop")).json()
    assert (step["speak"], step["tokens"]) == (None, [])
    mock.set(answer=STEP + "\n<constraint>\nНе используй very\n</constraint>")
    step = (await hub.post("/languages/step", language="en", format="constraint")).json()
    assert step["constraint"] == "Не используй very"
    mock.set(answer=grade(1.0))
    fields = {k: step[k] for k in ("language", "item", "step_id")}
    await hub.post("/languages/answer", **fields, answer="It was great")
    assert "Обязательное правило: Не используй very" in json.dumps(
        mock.calls()[0]["body"], ensure_ascii=False
    )


async def test_hint(study, mock):  # noqa: F811
    hub = study()
    mock.set(answer=STEP)
    step = (await hub.post("/languages/step", language="es")).json()
    fields = {k: step[k] for k in ("language", "item", "step_id")}
    assert (await hub.post("/languages/hint", **fields)).json()["hint"] == "Начни с quiero"
    mock.set(answer=grade(1.0))
    result = (await hub.post("/languages/answer", **fields, answer="x")).json()
    assert (result["mastery"], result["srs"]["reps"], result["engine"]["hints"]) == (0.8, 0, 1)


# --- проверка ---


async def test_unconfirmed_usage_stays_unverified(study, mock, clock):  # noqa: F811
    hub = study()
    mock.set(answer=STEP, verdict="VERDICT: UNSURE\n- регистр не подтверждён")
    response = await hub.post("/languages/step", language="fr")
    step = response.json()
    assert response.headers["x-fact-check"] == "unverified"
    assert step["verification"] == "[UNVERIFIED]" and "[UNVERIFIED]" in step["explanation"]
    check = json.dumps(mock.calls()[1]["body"], ensure_ascii=False)
    assert "UNSURE, а не OK" in check and "googleSearch" in check
    mock.set(answer=grade(1.0, corrections="a => b"))
    fields = {k: step[k] for k in ("language", "item", "step_id")}
    result = (await hub.post("/languages/answer", **fields, answer="x")).json()
    assert result["verification"] == "[UNVERIFIED]" and "[UNVERIFIED]" in result["feedback"]
    assert result["mastery"] == 0.84 and result["srs"]["reps"] == 0
    assert (await overview(hub, "fr"))["errors_total"] == 0  # такую правку не заучиваем
    diary = (await hub.client.get(f"/languages/diaries/fr/{step['item']}")).text
    assert "[UNVERIFIED] usage et normes non vérifiés" in diary
    assert "[UNVERIFIED] a => b" in diary


async def test_disputed(study, mock):  # noqa: F811
    hub = study()
    mock.set(answer=STEP, verdict="VERDICT: ISSUES\n- так не говорят")
    step = (await hub.post("/languages/step", language="es")).json()
    assert (step["status"], step["step_id"], step["question"]) == ("disputed", None, None)
    mock.set(answer=STEP)
    step = (await hub.post("/languages/step", language="es")).json()
    fields = {k: step[k] for k in ("language", "item", "step_id")}
    mock.set(answer=grade(0.1), verdict="VERDICT: ISSUES\n- оценка неверна")
    result = (await hub.post("/languages/answer", **fields, answer="x")).json()
    assert (result["status"], result["scores"], result["srs"]) == ("disputed", None, None)
    mock.set(answer=grade(1.0))
    assert (await hub.post("/languages/answer", **fields, answer="x")).json()["status"] == "graded"
    assert hub.state.reserved() == 0


async def test_incomplete_answers(study, mock):  # noqa: F811
    hub = study()
    assert (await hub.post("/languages/step", language="es")).status_code == 502
    mock.set(answer=STEP)
    step = (await hub.post("/languages/step", language="es")).json()
    fields = {k: step[k] for k in ("language", "item", "step_id")}
    mock.set()
    assert (await hub.post("/languages/answer", **fields, answer="x")).status_code == 502
    old = fields | {"step_id": "0" * 12}
    assert (await hub.post("/languages/answer", **old, answer="x")).status_code == 409


# --- под-лимит ---


async def test_sublimit_stops_languages_but_not_school(study, mock):  # noqa: F811
    hub = study()
    quota = (await hub.get("/languages"))["quota"]
    assert quota == {"limit": 140_000, "used": 0}  # 40% от 35% миллиона
    await turn(hub, mock, "es")
    assert (await hub.get("/languages"))["quota"]["used"] == 400 == hub.state.used()

    spent = hub.state.reserve(0, 0, 10**9, "languages", 10**9)
    hub.state.record(spent, "test", 139_000)
    hub.state.release(spent)
    mock.set(answer=STEP)
    response = await hub.post("/languages/step", language="es")
    assert response.status_code == 429 and "languages token quota" in response.json()["detail"]
    school = "<question>\nQ\n</question>\n<expected>\nE\n</expected>"
    mock.set(answer=school)
    assert (await hub.post("/step", subject="maths")).status_code == 200
    assert (await hub.get("/languages"))["quota"]["used"] == 139_400  # школа туда не пишет


async def test_department_share_still_applies(study, mock, config_dir):  # noqa: F811
    write_quotas(config_dir, 1000)
    hub = study()
    mock.set(answer=STEP)
    response = await hub.post("/languages/step", language="es")
    assert response.status_code == 429


def test_sublimit_is_checked_at_start(study, config_dir):  # noqa: F811
    path = config_dir / "quotas.yaml"
    raw = yaml.safe_load(path.read_text())
    assert [raw["departments"][d]["share_percent"] for d in ("coding", "study", "daily")] == [
        50, 35, 15,
    ]  # fmt: skip
    del raw["departments"]["study"]["sublimits"]
    path.write_text(yaml.safe_dump(raw))
    with pytest.raises(RuntimeError, match="sublimits"):
        study()
    raw["departments"]["study"]["sublimits"] = {"languages": 0}
    with pytest.raises(ValueError):
        Quotas.model_validate(raw)


# --- наборы ---


def test_packs(tmp_path):
    root = ROOT / "departments" / "study" / "languages"
    packs = load_packs(root)
    assert tuple(packs) == CODES
    assert packs["en"].queue[0] == "error" and packs["es"].queue[0] == "due"
    assert len({tuple(p.formats) for p in packs.values()}) == 3
    for code in CODES:
        (tmp_path / f"{code}.yaml").write_text((root / f"{code}.yaml").read_text())
    broken = re.sub(
        r"requires: \[hay\]", "requires: [porque]", (root / "es.yaml").read_text(), count=1
    )
    (tmp_path / "es.yaml").write_text(broken)
    with pytest.raises(RuntimeError, match="listed above"):
        load_packs(tmp_path)


def test_shuffle_is_repeatable_and_never_shows_the_answer():
    for n in range(50):
        assert shuffled(["yo", "quiero", "agua"], str(n)) == shuffled(
            ["yo", "quiero", "agua"], str(n)
        )
        assert shuffled(["yo", "quiero"], str(n)) == ["quiero", "yo"]
    assert shuffled([], "x") == [] and shuffled(["a"], "x") == ["a"]


def test_node_defaults():
    node = Memory.item({"items": {}}, "x")
    assert node["srs"] is None and node["engine"] == telemetry.new_engine()
