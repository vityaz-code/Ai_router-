"""Навыки: когда открываются, как растут, что не засчитывается, связь с лентой и изоляция."""

import json
from datetime import date, timedelta

import skills
from test_feed import SPEC, animate, feed, show  # noqa: F401
from test_languages import STEP, grade, overview, turn
from test_study import study  # noqa: F401
from test_study_modes import clock  # noqa: F401

DAY = date(2026, 3, 1)


def give(skill, **changes):
    answer = {
        "quality": 0.9, "verified": True, "known": True, "on_time": True, "hint": False,
        "format": "pattern", "today": DAY,
    }  # fmt: skip
    return skills.answered(skill, **(answer | changes))


async def skill(hub, code="es", item="ser_presentarse"):
    items = (await overview(hub, code))["items"]
    return next(entry["skill"] for entry in items if entry["id"] == item)


# --- правила ---


def test_verified_answer_unlocks_once():
    opened, event, xp = give(skills.new_skill())
    assert (event, xp, opened["unlocked"], opened["evidence"]) == ("unlocked", 10, True, 1)
    again, event, xp = give(opened, today=DAY + timedelta(days=1))
    assert (event, xp, again["evidence"]) == ("level_up", 10, 2)
    assert give(skills.new_skill()) == give(skills.new_skill())  # тот же ответ - тот же итог


def test_same_format_on_the_same_day_counts_once():
    opened, *_ = give(skills.new_skill())
    same, event, xp = give(opened)
    assert (same, event, xp) == (opened, "repeat", 0)
    other, event, xp = give(opened, format="assembly", on_time=False)
    assert (event, xp) == ("xp", 4)
    assert give(other, on_time=False)[1:] == give(other, format="assembly")[1:] == ("repeat", 0)


def test_what_does_not_unlock():
    fresh = skills.new_skill()
    assert give(fresh, quality=0.59) == (fresh, None, 0)
    weak, event, xp = give(fresh, known=False, hint=True)
    assert (event, xp, weak["unlocked"]) == ("xp", 5, False)
    assert skills.public(weak, "es.x", True)["tier"] == 0
    # Тот же формат в тот же день открывает навык, но XP второй раз не даёт
    opened, event, xp = give(weak)
    assert (event, xp, opened["xp"], opened["evidence"]) == ("unlocked", 0, 5, 1)


def test_unverified_answers_are_counted_apart():
    guess, event, xp = give(skills.new_skill(), verified=False)
    assert (event, xp, guess["evidence"], guess["unverified"]) == ("unverified", 0, 0, 1)
    shown = skills.public(guess, "es.x", True)
    assert (shown["unlocked"], shown["verification"], shown["due"]) == (
        False,
        "[UNVERIFIED]",
        False,
    )
    opened, event, _ = give(guess)  # непроверенный ответ не занимает место проверенного
    assert (
        event == "unlocked" and skills.public(opened, "es.x", False)["verification"] == "verified"
    )
    later, event, _ = give(opened, verified=False)
    assert (event, later["xp"], later["unverified"]) == ("unverified", 10, 2)


def test_tiers():
    assert [skills.tier(xp) for xp in (0, 19, 20, 44, 45, 80, 119, 120, 999)] == [
        1, 1, 2, 2, 3, 4, 4, 5, 5,
    ]  # fmt: skip
    state, events = skills.new_skill(), []
    for number in range(13):
        state, event, _ = give(state, today=DAY + timedelta(days=number))
        events.append(event)
    assert events.count("unlocked") == 1 and events.count("level_up") == 4
    top = skills.public(state, "es.x", False)
    assert (top["tier"], top["next_xp"], skills.target_tier(top)) == (5, None, 5)
    middle = skills.public(skills.new_skill() | {"unlocked": True, "xp": 30}, "es.x", False)
    assert (middle["tier_xp"], middle["next_xp"], skills.target_tier(middle)) == (20, 45, 3)


# --- занятие ---


async def test_answer_unlocks_the_skill(study, mock, clock):  # noqa: F811
    hub = study()
    assert (await skill(hub))["unlocked"] is False
    _, result = await turn(hub, mock, "es")
    event = result["skill_event"]
    assert (event["kind"], event["xp"], event["verification"]) == ("unlocked", 10, "verified")
    assert event["reel"] is None and event["skill"] == await skill(hub)
    assert (event["skill"]["id"], event["skill"]["language"], event["skill"]["tier"]) == (
        "es.ser_presentarse", "es", 1,
    )  # fmt: skip
    assert event["skill"]["due"] is False

    _, result = await turn(hub, mock, "es", item="ser_presentarse", format=event_format(hub))
    assert result["skill_event"]["kind"] == "repeat"
    clock.forward(days=1)
    assert (await skill(hub))["due"] is True
    _, result = await turn(hub, mock, "es")
    assert (result["skill_event"]["kind"], result["skill_event"]["skill"]["tier"]) == (
        "level_up",
        2,
    )


def event_format(hub, code="es", item="ser_presentarse"):
    state = json.loads((hub.data / "srs" / f"lang_{code}.json").read_text())
    return state["items"][item]["skill"]["counted"][0]


async def test_unconfirmed_answers_do_not_unlock(study, mock):  # noqa: F811
    hub = study()
    _, failed = await turn(hub, mock, "es", 0.3)
    assert failed["skill_event"] is None

    mock.set(answer=STEP)
    step = (await hub.post("/languages/step", language="es", item="ser_presentarse")).json()
    fields = {k: step[k] for k in ("language", "item", "step_id")}
    mock.set(answer=grade(1.0), verdict="VERDICT: ISSUES\n- ошибка в оценке")
    disputed = (await hub.post("/languages/answer", **fields, answer="x")).json()
    assert (disputed["status"], disputed["skill_event"]) == ("disputed", None)

    mock.set({"gemini": "500"}, answer=grade(1.0))
    event = (await hub.post("/languages/answer", **fields, answer="x")).json()["skill_event"]
    assert (event["kind"], event["xp"], event["verification"]) == ("unverified", 0, "[UNVERIFIED]")
    shown = await skill(hub)
    assert (shown["unlocked"], shown["evidence"], shown["unverified"]) == (False, 0, 1)
    # Тот же шаг второй раз не примут
    assert (await hub.post("/languages/answer", **fields, answer="x")).status_code == 409


async def test_answers_given_before_skills_existed(study, mock):  # noqa: F811
    hub = study()
    await turn(hub, mock, "es")
    path = hub.data / "srs" / "lang_es.json"
    state = json.loads(path.read_text())
    del state["items"]["ser_presentarse"]["skill"]
    path.write_text(json.dumps(state))
    old = await skill(hub)
    assert (old["unlocked"], old["tier"], old["xp"], old["evidence"]) == (True, 1, 0, 1)


# --- лента ---


async def test_reel_carries_its_skill_and_levels_it_up(feed, mock, clock):  # noqa: F811
    hub = feed()
    card = (await animate(hub, mock))["card"]
    assert (card["skill_id"], card["target_tier"]) == ("es.ser_presentarse", 1)
    assert card["skill"]["unlocked"] is False  # объяснение само навык не открывает
    _, result = await turn(hub, mock, "es", item="ser_presentarse", reel=card["id"])
    assert result["skill_event"]["reel"] == card["id"]
    (shown,) = (await show(hub))["items"]
    assert (shown["target_tier"], shown["skill"]["tier"], shown["skill"]["xp"]) == (2, 1, 10)
    for _ in range(3):  # сколько ленту ни смотри, навык не растёт
        await show(hub)
    assert (await skill(hub))["xp"] == 10
    clock.forward(days=1)
    _, result = await turn(hub, mock, "es", item="ser_presentarse", reel=card["id"])
    assert result["skill_event"]["kind"] == "level_up"
    mock.set(answer=STEP)
    wrong = await hub.post("/languages/step", language="es", reel="../x")
    assert wrong.status_code == 422


async def test_practice_puts_the_skill_first(feed, mock):  # noqa: F811
    hub = feed()
    await animate(hub, mock)
    await turn(hub, mock, "es")
    for _ in range(2):
        await animate(hub, mock, answer=SPEC)
    usual = [i["item"] for i in (await show(hub))["items"]]
    assert usual == ["querer", "hay", "ser_presentarse"]
    shown = await show(hub, "es/ser_presentarse")
    assert [i["item"] for i in shown["items"]] == ["ser_presentarse", "querer", "hay"]
    assert shown["next"]["item"] == "ser_presentarse"
    # Закрытое по i+1 вперёд не лезет: предлагается то, что нужно раньше
    assert (await show(hub, "es/me_pone"))["next"]["item"] != "me_pone"
    assert (await hub.client.get("/languages/feed/es/unknown")).status_code == 404


# --- изоляция ---


async def test_skills_stay_in_their_language_and_away_from_school(study, mock):  # noqa: F811
    hub = study()
    hub.master("maths", "calcul_litteral")
    school = {p: p.read_bytes() for p in (hub.data / "skills").rglob("*") if p.is_file()}
    assert school
    await turn(hub, mock, "es")
    assert {p: p.read_bytes() for p in (hub.data / "skills").rglob("*") if p.is_file()} == school
    for code in ("fr", "en"):
        assert not any(i["skill"]["unlocked"] for i in (await overview(hub, code))["items"])
    ids = [i["skill"]["id"] for c in ("es", "fr", "en") for i in (await overview(hub, c))["items"]]
    assert len(ids) == len(set(ids))


async def test_skill_data_holds_no_answers(study, mock):  # noqa: F811
    hub = study()
    _, result = await turn(hub, mock, "es")
    state = json.loads((hub.data / "srs" / "lang_es.json").read_text())
    stored = json.dumps(state["items"]["ser_presentarse"]["skill"], ensure_ascii=False)
    event = json.dumps(result["skill_event"], ensure_ascii=False)
    assert "Quiero agua" not in stored + event and "ОБРАЗЕЦ" not in stored + event
