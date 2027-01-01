"""Портрет: GapDetector, каталог вузов с датами проверки, три трека и пробелы первыми в ленте."""

import json
from datetime import date, timedelta

import gaps
import pytest
import yaml
from conftest import ROOT
from language_feed import load_feed_config
from languages import DIMENSIONS as LANGUAGE_DIMENSIONS
from languages import load_packs
from portrait import level_gap
from pydantic import ValidationError
from study_subjects import Subjects
from test_feed import animate, feed  # noqa: F401
from test_languages import turn
from test_study import STEP, day, grading, study  # noqa: F401
from test_study_cours import by_id, edit, exam, lesson, taught
from test_study_modes import clock, solve  # noqa: F401
from universities import FolderCatalog, Source, University, check, trust

TODAY = date(2027, 1, 1)
SCHOOL = ("terminologie", "methode", "transfert", "redaction")
URL = "https://uni.example/admission"


def source(**fields):
    return {"url": URL, "retrieved": "2026-12-01", "verified_on": None} | fields


def need(kind, **fields):
    return {"id": f"{kind}_need", "kind": kind, "text": "Условие", "source": source()} | fields


def target(*needs, **fields):
    raw = {
        "version": 1, "name": "Uni", "country": "X", "programme": "BSc",
        "intake": 2099, "requirements": list(needs),
    }  # fmt: skip
    return University.model_validate(raw | fields)


@pytest.fixture
def portrait(study, monkeypatch):  # noqa: F811
    """Каталог подменяется своим источником: так подключается любой другой."""

    def start(**targets):
        class Mine:
            def load(self):
                return targets

        if targets:
            monkeypatch.setattr("app.FolderCatalog", lambda *_: Mine())
        return study()

    return start


async def show(hub):
    response = await hub.client.get("/portrait")
    assert response.status_code == 200, response.text
    return response.json()


# --- GapDetector ---


@pytest.mark.parametrize(
    "score, verified, flags, kind",
    [
        (None, 0, {}, "unseen"),
        (None, 3, {"overdue": True, "doubt": True}, "unseen"),
        (0.99, 0, {}, "unverified_only"),
        (0.2, 0, {"doubt": True}, "unverified_only"),  # сначала нужна хоть одна проверка
        (0.84, 1, {}, "fragile"),
        (0.84, 1, {"overdue": True}, "fragile"),  # низкий уровень не «устарел», он низкий
        (0.95, 2, {"doubt": True}, "fragile"),
        (0.85, 1, {"overdue": True}, "stale_high"),
        (0.85, 1, {}, None),
        (0.6, 1, {"goal": 0.6}, None),
        (0.86, 1, {"goal": 0.9}, "fragile"),
    ],
)
def test_detect(score, verified, flags, kind):
    assert gaps.detect(score, verified, **flags) == kind


def test_rank_puts_important_gaps_first():
    def unit(item, *cells):
        rows = [
            {"name": f"d{i}", "score": score, "gap": gap} for i, (score, gap) in enumerate(cells)
        ]
        return gaps.unit(item, item, rows)

    units = [
        unit("new", (None, "unseen")),
        unit("closed", (0.9, None)),
        unit("stale", (0.9, "stale_high"), (None, "unseen")),
        unit("weak", (0.7, "fragile")),
        unit("weaker", (0.9, None), (0.3, "fragile"), (0.5, "fragile")),
        unit("claimed", (0.9, "unverified_only")),
        unit("new2", (None, "unseen")),
    ]
    ranked = gaps.rank(units)
    assert [u["item"] for u in ranked] == ["weaker", "weak", "claimed", "stale", "new", "new2"]
    assert ranked[0]["dimension"] == "d1"
    assert gaps.counts(units) == {
        "fragile": 2, "unverified_only": 1, "stale_high": 1, "unseen": 2,
    }  # fmt: skip


def test_proof_counts_only_verified_answers_per_dimension():
    node = {"dimensions": {}, "verified_answers": 0}
    node["proof"] = gaps.prove(node, {"usage": 1.0}, False, TODAY)
    assert node["proof"] == {}
    node["proof"] = gaps.prove(node, {"usage": 1.0}, True, TODAY)
    node["proof"] = gaps.prove(node, {"usage": 1.0, "production": 0}, True, TODAY + timedelta(1))
    assert node["proof"] == {
        "usage": {"verified": 2, "last": "2027-01-02"},
        "production": {"verified": 1, "last": "2027-01-02"},
    }


def test_old_answers_are_proven_without_a_made_up_date():
    old = {"dimensions": {"usage": 0.9}, "verified_answers": 2}
    assert gaps.proof_of(old) == {"usage": {"verified": 2, "last": None}}
    assert not gaps.expired(None, TODAY, 30)
    assert gaps.proof_of({"dimensions": {"usage": 0.9}, "verified_answers": 0}) == {}
    assert gaps.expired("2026-12-02", TODAY, 30) and not gaps.expired("2026-12-03", TODAY, 30)


# --- каталог вузов ---


@pytest.mark.parametrize(
    "verified_on, intake, reason",
    [
        (None, 2027, "not_checked"),
        ("2026-12-20", 2027, None),
        ("2026-07-05", 2027, None),  # ровно 180 дней
        ("2026-07-04", 2027, "outdated"),
        ("2027-01-02", 2027, "not_checked"),  # дата из будущего ничего не подтверждает
        ("2026-12-20", 2026, "intake_passed"),
    ],
)
def test_trust_shows_dates_and_reason(verified_on, intake, reason):
    made = Source.model_validate(source(retrieved="2026-07-01", verified_on=verified_on))
    assert trust(made, intake, TODAY) == {
        "verification": "[UNVERIFIED]" if reason else "verified",
        "reason": reason,
        "source_url": URL,
        "retrieved": "2026-07-01",
        "verified_on": verified_on,
    }


@pytest.mark.parametrize(
    "broken",
    [
        need("subject"),
        need("language"),
        need("manual", subject="maths"),
        need("subject", subject="maths", level="B2"),
        need("language", language="fr", minimum=12),
        need("language", language="fr", level="B3"),
        need("language", language="fr", dimensions={"usage": 1.2}),
        need("manual", source=source(url="http://uni.example")),
        need("manual", source=source(url="javascript:alert(1)")),
        need("manual", source={"url": URL}),  # без даты записи нельзя
        need("manual", source=source(verified_on="2026-11-01")),  # сверили раньше, чем записали
    ],
)
def test_bad_requirement_is_rejected(broken):
    with pytest.raises(ValidationError):
        target(broken)


@pytest.mark.parametrize(
    "needs, message",
    [
        ([need("subject", subject="alchimie")], "unknown subject"),
        ([need("language", language="de")], "unknown language"),
        ([need("language", language="fr", dimensions={"oral": 0.9})], "unknown dimensions"),
        ([need("manual"), need("manual")], "ids repeat"),
        (
            [need("language", language="fr"), need("language", language="fr", id="b")],
            "one requirement per language",
        ),
    ],
)
def test_catalog_is_checked_at_start(needs, message):
    with pytest.raises(RuntimeError, match=message):
        check({"uni": target(*needs)}, ["maths"], {"fr": LANGUAGE_DIMENSIONS})


def test_shipped_catalog_is_valid_and_claims_nothing_unchecked(tmp_path):
    department = ROOT / "departments" / "study"
    catalog = FolderCatalog(department / "universities").load()
    subjects = Subjects(ROOT / "config" / "study_subjects.yaml", tmp_path)
    packs = load_packs(department / "languages")
    check(catalog, subjects.catalog.subjects, dict.fromkeys(packs, LANGUAGE_DIMENSIONS))
    assert set(catalog) == {"epfl_bachelor", "tudelft_engineering"}
    for entry in catalog.values():
        for item in entry.requirements:
            shown = trust(item.source, entry.intake, TODAY)
            # Страницы ещё никто не сверял, порогов из головы в каталоге нет.
            assert shown["reason"] == "not_checked" and item.minimum is None


def test_folder_catalog_reads_any_yaml(tmp_path):
    raw = target(need("manual")).model_dump(mode="json")
    (tmp_path / "my_uni.yaml").write_text(yaml.safe_dump(raw))
    assert FolderCatalog(tmp_path).load()["my_uni"].name == "Uni"
    (tmp_path / "Bad-Id.yaml").write_text(yaml.safe_dump(raw))
    with pytest.raises(RuntimeError, match="bad id"):
        FolderCatalog(tmp_path).load()


def test_level_gap_counts_steps():
    assert [level_gap(*pair) for pair in (("A1", "B2"), ("B2", "B2"), ("C1", "B2"), ("A1", None))] \
        == [3, 0, 0, None]  # fmt: skip


# --- школа ---


async def test_school_gaps_follow_the_lessons_and_the_next_ds(portrait, mock):
    hub = portrait()
    await hub.sync(
        pronote=taught(
            lesson("Calcul littéral", -20),
            lesson("Probabilités", -19),
            lesson("Dérivation", -1),
            records=[exam("DS de mathématiques : dérivation", due=6)],
        )
    )
    full = dict.fromkeys(SCHOOL, 0.9)
    edit(hub, "calcul_litteral", dimensions=full | {"redaction": 0.5}, verified_answers=2)
    edit(hub, "probabilites", dimensions=full, verified_answers=0)
    shown = await show(hub)
    maths = by_id(shown["school"]["subjects"], "maths", "subject")
    found = {g["item"]: g for g in maths["gaps"]}
    assert maths["topics"] == 3
    assert (found["calcul_litteral"]["kind"], found["calcul_litteral"]["dimension"]) == (
        "fragile", "redaction",
    )  # fmt: skip
    assert found["probabilites"]["kind"] == "unverified_only"
    assert found["derivation"]["kind"] == "unseen"
    assert found["derivation"]["test_due"] == day(6)
    due = [g["test_due"] for g in maths["gaps"]]
    assert due == sorted(due, key=lambda d: d or "9999")  # темы контрольной первыми
    assert mock.calls() == [] and hub.state.used() == 0


async def test_school_mastery_becomes_stale_after_review_days(portrait, mock, clock):  # noqa: F811
    hub = portrait()
    await hub.sync(pronote=taught(lesson("Calcul littéral", -1)))

    async def gap():
        maths = by_id((await show(hub))["school"]["subjects"], "maths", "subject")
        return next((g for g in maths["gaps"] if g["item"] == "calcul_litteral"), None)

    for _ in range(4):
        await solve(hub, mock, concept="calcul_litteral", ignore_fatigue=True)
        clock.forward(minutes=1)
    assert await gap() is None
    clock.forward(days=29)
    assert await gap() is None
    clock.forward(days=1)
    stale = await gap()
    assert stale["kind"] == "stale_high"
    row = stale["dimensions"][0]
    assert row["verified"] == 4 and row["last_verified"] is not None and row["score"] >= 0.85

    # Один непроверенный ответ не освежает дату.
    mock.set({"gemini": "500"}, answer=STEP)
    step = (await hub.post("/step", subject="maths", concept="calcul_litteral")).json()
    mock.set({"gemini": "500"}, answer=grading(1.0))
    fields = {k: step[k] for k in ("subject", "concept", "step_id")}
    await hub.post("/answer", **fields, answer="x")
    again = await gap()
    assert again["dimensions"][0]["last_verified"] == row["last_verified"]


async def test_low_school_grade_makes_a_high_level_fragile(portrait):
    hub = portrait()
    await hub.sync(pronote=taught(lesson("Calcul littéral", -1)))
    hub.master("maths", "calcul_litteral")
    edit(hub, "calcul_litteral", recheck={"reason": "low_grade", "since": day(-1)})
    maths = by_id((await show(hub))["school"]["subjects"], "maths", "subject")
    assert maths["gaps"][0]["kind"] == "fragile"


# --- вуз и языки ---


async def test_university_binds_subjects_and_language_profiles(portrait, mock):
    checked = source(retrieved=day(-5), verified_on=day(-3))
    hub = portrait(
        uni=target(
            need("subject", id="maths", subject="maths", minimum=12, source=checked),
            need("subject", id="physics", subject="physique_chimie"),
            need("language", language="es", level="B2", dimensions={"production": 0.95}),
            need("manual"),
        ),
        other=target(need("manual")),
    )
    await hub.sync(pronote=taught(lesson("Calcul littéral", -1)))
    hub.master("maths", "calcul_litteral")
    before = await show(hub)
    assert before["universities"]["selected"] is None
    assert before["universities"]["requirements"] == []
    assert [c["id"] for c in before["universities"]["catalog"]] == ["uni", "other"]
    spanish = by_id(before["languages"], "es", "language")
    assert (spanish["required_level"], spanish["level_gap"]) == (None, None)
    assert {d["goal"] for d in spanish["dimensions"]} == {0.85}

    await turn(hub, mock, "es")
    chosen = (await hub.post("/portrait/target", target="uni")).json()
    assert chosen == await show(hub)
    rows = chosen["universities"]["requirements"]
    maths, physics, language, manual = rows
    assert (maths["status"], maths["lacks"], maths["goal_source"]) == ("met", 0.0, "catalog")
    assert (maths["verification"], maths["verified_on"]) == ("verified", day(-3))
    assert (physics["status"], physics["points"], physics["goal"], physics["goal_source"]) == (
        "no_data", None, 16.0, "own_target",
    )  # fmt: skip
    assert (physics["verification"], physics["reason"]) == ("[UNVERIFIED]", "not_checked")
    assert (language["status"], language["course_level"], language["level_gap"]) == ("gap", "A1", 3)
    assert manual["status"] == "manual"
    assert chosen["universities"]["summary"] == {
        "met": 1, "gap": 1, "no_data": 1, "manual": 1, "unverified": 3,
    }  # fmt: skip
    spanish = by_id(chosen["languages"], "es", "language")
    assert (spanish["required_level"], spanish["goal_source"]) == ("B2", "catalog")
    assert {d["name"]: d["goal"] for d in spanish["dimensions"]}["production"] == 0.95
    # Чужой язык требованием испанского не задет.
    assert by_id(chosen["languages"], "fr", "language")["required_level"] is None

    cleared = (await hub.post("/portrait/target")).json()  # так null присылает телефон
    assert cleared["universities"]["selected"] is None
    await hub.post("/portrait/target", target="uni")
    cleared = (await hub.post("/portrait/target", target=None)).json()
    assert cleared["universities"]["selected"] is None


async def test_target_must_exist_and_survives_restart(portrait):
    hub = portrait(uni=target(need("manual")))
    assert (await hub.post("/portrait/target", target="nope")).status_code == 404
    assert (await hub.post("/portrait/target", target="../x")).status_code == 422
    await hub.post("/portrait/target", target="uni")
    assert (await show(portrait(uni=target(need("manual")))))["universities"]["selected"] == "uni"
    gone = await show(portrait(other=target(need("manual"))))
    assert gone["universities"]["selected"] is None  # вуз убрали из каталога


async def test_portrait_keeps_tracks_apart(portrait, mock):
    """Ответ по языку не меняет школьную часть, а выбор вуза не трогает ни школу, ни языки."""
    hub = portrait(uni=target(need("language", language="es", level="B2")))
    await hub.sync(pronote=taught(lesson("Calcul littéral", -1)))
    school = (await show(hub))["school"]
    await turn(hub, mock, "es")
    assert (await show(hub))["school"] == school

    def files():
        kept = [p for p in hub.data.rglob("*") if p.is_file() and "portrait" not in p.parts]
        return {p: p.read_bytes() for p in kept}

    before, used = files(), hub.state.used()
    await hub.post("/portrait/target", target="uni")
    await show(hub)
    assert files() == before and hub.state.used() == used
    saved = json.loads((hub.data / "portrait" / "target.json").read_text())
    assert saved == {"target": "uni"}


async def test_language_profile_counts_proof_and_staleness(portrait, mock, clock):  # noqa: F811
    hub = portrait()

    async def spanish():
        return by_id((await show(hub))["languages"], "es", "language")

    empty = await spanish()
    assert empty["counts"]["unseen"] == empty["total"] and empty["started"] == 0
    assert {d["gap"] for d in empty["dimensions"]} == {"unseen"}

    item = empty["gaps"][0]["item"]
    for _ in range(4):
        await turn(hub, mock, "es", item=item, ignore_fatigue=True)
        clock.forward(minutes=1)
    fresh = await spanish()
    assert item not in [g["item"] for g in fresh["gaps"]]
    assert [d["verified"] for d in fresh["dimensions"]] == [4, 4, 4]
    clock.forward(days=200)
    stale = next(g for g in (await spanish())["gaps"] if g["item"] == item)
    assert stale["kind"] == "stale_high"
    listed = (await hub.get("/languages"))["languages"]
    shown = by_id(by_id(listed, "es", "id")["items"], item, "id")
    assert (shown["gap"], shown["gap_dimension"]) == ("stale_high", stale["dimension"])


# --- лента ---


async def test_practice_puts_top_gaps_first(feed, mock, clock):  # noqa: F811
    hub = feed()
    level = load_feed_config(ROOT / "config" / "study_feed.yaml").languages["es"].cefr
    items = [g["item"] for g in by_id((await show(hub))["languages"], "es", "language")["gaps"]]
    first, second = (i["id"] for i in (await hub.get("/languages"))["languages"][0]["items"][:2])
    assert items[0] == first
    for _ in range(3):
        await turn(hub, mock, "es", item=first, ignore_fatigue=True)
        clock.forward(minutes=1)
    await turn(hub, mock, "es", score=0.2, item=second, ignore_fatigue=True)
    await animate(hub, mock, item=first)
    await animate(hub, mock, item=second)

    usual = (await hub.client.get("/languages/feed/es")).json()
    practice = (await hub.client.get("/languages/feed/es/gaps")).json()
    assert {c["item"] for c in usual["items"]} == {c["item"] for c in practice["items"]}
    assert practice["items"][0]["item"] == second
    assert practice["items"][0]["gap"] == "fragile"
    assert practice["next"]["item"] == second
    assert practice["level"] == level
    # Выбранный навык важнее самого большого пробела.
    chosen = (await hub.client.get(f"/languages/feed/es/{first}")).json()
    assert [c["item"] for c in chosen["items"]] == [first, second]
