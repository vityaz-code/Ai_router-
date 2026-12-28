"""Le cours, готовность к 16/20, школьные оценки и план до контрольной."""

import json
from datetime import date, timedelta

import pronotepy
import pytest
import requests
from study_adaptive import DIMENSIONS
from study_connectors import LESSON_DAYS, Fetched, Record
from study_grades import read_feedback
from study_readiness import phases, summary, topic
from test_study import (  # noqa: F401
    STEP,
    TODAY,
    WINDOW,
    answer,
    classroom,
    day,
    grade,
    grading,
    homework,
    pronote,
    study,
    utc,
)

GOOD = dict.fromkeys(DIMENSIONS, 0.9)


def lesson(title, offset=-1, text="", label="MATHEMATIQUES", source="pronote", kind="lesson"):
    key = f"{day(offset)}|{label}|{title}"
    return Record(source, kind, label, title, text, key=key, published=day(offset))


def exam(title="DS de mathématiques", due=10, **fields):
    return Record("pronote", "test", "MATHEMATIQUES", title, due=day(due), **fields)


def taught(*lessons, records=()):
    return Fetched(list(records), lessons=list(lessons))


def edit(hub, concept, subject="maths", **fields):
    """Правит понятие в карте мастерства, минуя модели."""
    path = hub.data / "skills" / subject / "mastery.json"
    path.parent.mkdir(parents=True, exist_ok=True)
    data = json.loads(path.read_text()) if path.exists() else {}
    data[concept] = data.get(concept, {}) | fields
    path.write_text(json.dumps(data))


def stored(hub, concept, subject="maths"):
    return json.loads((hub.data / "skills" / subject / "mastery.json").read_text())[concept]


def by_id(rows, value, key="concept"):
    return next(row for row in rows if row[key] == value)


# --- чтение уроков ---


def notebook(label, offset, *contents, hour="08:00:00"):
    """Элемент ListeCahierDeTextes, как его отдаёт PRONOTE."""

    def content(title, html, category="Cours", files=()):
        return {
            "L": title,
            "descriptif": {"_T": 21, "V": html},
            "categorie": {"_T": 24, "V": {"L": category}},
            "ListePieceJointe": {"_T": 24, "V": [{"G": 1, "N": "1", "L": f} for f in files]},
        }

    moment = TODAY + timedelta(days=offset)
    return {
        "Matiere": {"_T": 24, "V": {"L": label}},
        "Date": {"_T": 7, "V": f"{moment:%d/%m/%Y} {hour}"},
        "listeContenus": {"_T": 24, "V": [content(*c) for c in contents]},
    }


def test_pronote_lessons(pronote):  # noqa: F811
    pronote.client.cours = [
        notebook(
            "MATHEMATIQUES",
            -7,
            ("Suites", "<div>Raison</div><div>Terme général</div>", "Cours", ["fiche.pdf"]),
            ("Exercices", "<div>Ex. 4</div>"),
        ),
        notebook("MATHEMATIQUES", -14, ("Suites", "")),
        notebook("SVT", -3, ("DS n°1", "", "Devoir sur table")),
        notebook("SES", -2),  # пустой урок
        notebook("SES", 3, ("Le marché", "")),  # план учителя на будущее
        notebook("SES", -LESSON_DAYS - 5, ("Ancien", "")),
    ]
    fetched = pronote.make().fetch(WINDOW)
    suites, before, ds = fetched.lessons
    assert (suites.kind, suites.title, suites.published) == ("lesson", "Suites", day(-7))
    assert suites.text == "Exercices\nRaison\nTerme général\nEx. 4"
    assert suites.attachments == (("fiche.pdf", None),)
    assert before.key != suites.key  # одинаковые еженедельные уроки не сливаются
    assert (ds.kind, ds.label) == ("test", "SVT")
    assert fetched.warnings == [] and {r.kind for r in fetched.records} <= {
        "homework",
        "test",
        "grade",
    }
    again = pronote.make().fetch(WINDOW).lessons
    assert [r.key for r in again] == [r.key for r in fetched.lessons]


@pytest.mark.parametrize(
    "error",
    [
        pronotepy.PronoteAPIError("Action not permitted. (onglet)"),
        requests.ConnectionError("https://u:SECRET-P@x"),
        KeyError("dataSec"),
    ],
)
def test_pronote_lessons_never_cost_the_homework(pronote, error):  # noqa: F811
    pronote.client.cours_error = error
    fetched = pronote.make().fetch(WINDOW)
    assert len(fetched.records) == 5 and fetched.lessons is None
    assert fetched.warnings == [f"cours unavailable: {type(error).__name__}"]


def test_classroom_materials(mock, monkeypatch):
    monkeypatch.setenv("NO_PROXY", "127.0.0.1")
    created = f"{day(-2)}T10:00:00Z"
    item = {"id": "m1", "title": "Suites", "description": "Raison", "creationTime": created}
    old = {"id": "m2", "title": "Ancien", "creationTime": f"{day(-LESSON_DAYS - 5)}T10:00:00Z"}
    data = {
        "courses": [{"id": "c1", "name": "Maths"}],
        "work": {"c1": [{"id": "w1", "title": "DM", "dueDate": utc(3)}]},
        "materials": {"c1": [item, old]},
    }
    mock.set(**data)
    fetched = classroom(mock).fetch(WINDOW)
    (found,) = fetched.lessons
    assert (found.kind, found.label, found.title) == ("lesson", "Maths", "Suites")
    assert (found.text, found.published) == ("Raison", day(-2))
    assert [r.title for r in fetched.records] == ["DM"] and fetched.warnings == []

    # Вход до появления этого scope: задания читаются, уроки - нет, и причина понятна
    mock.set({"materials": "403"}, **data)
    fetched = classroom(mock).fetch(WINDOW)
    assert [r.title for r in fetched.records] == ["DM"] and fetched.lessons is None
    (warning,) = fetched.warnings
    assert warning.startswith("cours unavailable") and "sign in again" in warning


# --- лента и связь с графом ---


async def test_lessons_do_not_touch_homework_or_quarantine(study):  # noqa: F811
    hub = study(["pronote"])
    lessons = [
        lesson("Suites arithmétiques : somme de termes", -3),
        lesson("Correction", -2),
        lesson("Guerre froide", -2, label="HISTOIRE-GEOGRAPHIE"),
        lesson("Réunion", -1, label="VIE DE CLASSE"),
    ]
    report = await hub.sync(pronote=taught(*lessons, records=[homework(title="DM")]))
    assert [e["type"] for e in report["events"]] == ["new_homework"]
    assert (report["status"], report["quarantine"], report["no_new_tasks"]) == ("ok", 0, False)
    assert report["cours"]["status"] == "ok" and report["cours"]["review"] == 2
    assert len(await hub.items()) == 1 and await hub.quarantine() == []

    feed = await hub.get("/cours")
    rows = {row["title"]: row for row in feed["lessons"]}
    suites = rows["Suites arithmétiques : somme de termes"]
    assert (suites["status"], suites["concepts"]) == ("mapped", ["suites"])
    assert "suites:somme_termes" in suites["methods"]
    assert rows["Guerre froide"]["status"] == "no_graph"  # связывать не с чем, не спрашиваем
    assert {r["title"]: r["reason"] for r in feed["review"]}["Correction"] == "concept_unknown"

    # Повторный опрос без изменений: новых заданий нет, уроки не мешают
    assert (await hub.sync())["no_new_tasks"] is True


async def test_unread_lessons_keep_the_old_ones_and_stay_partial(study):  # noqa: F811
    hub = study(["pronote"])
    await hub.sync(pronote=taught(lesson("Suites", -3), lesson("Dérivation", -2)))
    failed = Fetched([], ["cours unavailable: PronoteAPIError"])
    report = await hub.sync(pronote=failed)
    assert report["sources"]["pronote"]["status"] == "partial"
    assert report["no_new_tasks"] is None and report["cours"]["status"] == "partial"
    assert (await hub.get("/cours"))["total"] == 2
    assert (await hub.get("/readiness"))["cours"]["status"] == "partial"

    await hub.sync(pronote=taught(lesson("Suites", -3)))  # учитель убрал урок
    assert [x["title"] for x in (await hub.get("/cours"))["lessons"]] == ["Suites"]


async def test_older_lessons_outlive_the_window(study):  # noqa: F811
    hub = study(["pronote"])
    await hub.sync(pronote=taught(lesson("Suites", -3)))
    path = hub.data / "sync" / "cours.json"
    data = json.loads(path.read_text())
    (record,) = data["lessons"]["pronote"].values()
    for name, age in (("old", LESSON_DAYS + 30), ("ancient", 500)):
        data["lessons"]["pronote"][name] = record | {"published": day(-age), "title": name}
    path.write_text(json.dumps(data))
    await hub.sync(pronote=taught(lesson("Suites", -3)))
    titles = [x["title"] for x in (await hub.get("/cours"))["lessons"]]
    assert titles == ["Suites", "old"]


async def test_review_queue(study):  # noqa: F811
    hub = study(["pronote"])
    unknown = [lesson("Chapitre 4", d, label="GROUPE 2") for d in (-9, -2)]
    same = lesson("Suites", -1, label="GROUPE 2")
    await hub.sync(pronote=taught(*unknown, same))
    review = (await hub.get("/cours"))["review"]
    entry = by_id(review, "Chapitre 4", "title")
    assert (entry["count"], entry["reason"]) == (2, "unknown_subject")
    concept = {"id": entry["id"], "concepts": ["suites"]}
    assert (await hub.post("/cours", **concept)).status_code == 409  # сначала предмет

    # Предмет запоминается для всех уроков с этим названием
    assert (await hub.post("/cours", id=entry["id"], subject="maths")).json()["review"] == 1
    feed = await hub.get("/cours")
    assert by_id(feed["lessons"], "Suites", "title")["concepts"] == ["suites"]
    bad = concept | {"concepts": ["forces"]}
    assert (await hub.post("/cours", **bad)).status_code == 404
    assert (await hub.post("/cours", **concept)).json()["review"] == 0
    assert (await hub.post("/cours", id=entry["id"])).status_code == 422
    assert (await hub.post("/cours", **concept, ignore=True)).status_code == 422
    assert (await hub.post("/cours", id="0" * 12, ignore=True)).status_code == 404
    # Решение действует и на следующий такой же урок
    await hub.sync(pronote=taught(*unknown, same, lesson("Chapitre 4", 0, label="GROUPE 2")))
    assert (await hub.get("/cours"))["review"] == []
    assert (await hub.post("/cours", id=entry["id"], ignore=True)).json()["review"] == 0
    assert by_id((await hub.get("/cours"))["lessons"], "Chapitre 4", "title")["concepts"] == []


async def test_lesson_reaches_the_step_with_its_method(study, mock):  # noqa: F811
    hub = study(["pronote"])
    hub.master("maths", "calcul_litteral", "equations", "fonctions")
    await hub.sync(pronote=taught(lesson("Suites : somme de termes", text="COURS-SUITES")))
    mock.set(answer=STEP)
    step = (await hub.post("/step", subject="maths", concept="suites")).json()
    assert step["method"]["id"] == "somme_termes"
    sent = json.dumps(mock.calls(), ensure_ascii=False)
    assert "COURS-SUITES" in sent and f"Méthode visée : {step['method']['name']}" in sent
    mock.set(answer=grading(0.9))
    await answer(hub, step)
    assert stored(hub, "suites")["methods"]["somme_termes"]["verified"] == 1
    # Метод с урока проверен - дальше остальные
    mock.set(answer=STEP)
    again = (await hub.post("/step", subject="maths", concept="suites")).json()
    assert again["method"]["id"] != "" and again["method"]["id"] in {
        "nature_suite",
        "terme_general",
        "somme_termes",
    }


async def test_a_common_word_is_not_a_topic(study):  # noqa: F811
    hub = study(["pronote"])
    found = {
        "Distance entre deux villes": [],  # "distance" - ещё и метод valeur_absolue
        "Valeur absolue et distance": ["valeur_absolue"],
        "Théorème des gendarmes": ["limites"],  # метод из нескольких слов называет тему сам
    }
    await hub.sync(pronote=taught(*map(lesson, found)))
    lessons = (await hub.get("/cours"))["lessons"]
    assert {x["title"]: x["concepts"] for x in lessons} == found


# --- формула ---


def node(**fields):
    empty = {"dimensions": {}, "methods": {}, "verified_answers": 0}
    return empty | {"recheck": None, "calibration": None} | fields


def ready_node(**fields):
    skill = {"dimensions": dict(GOOD), "verified": 1}
    return node(dimensions=dict(GOOD), methods={"m": skill}, verified_answers=2) | fields


METHODS = {"m": "Méthode", "autre": "Autre"}


def test_topic_is_as_good_as_its_weakest_dimension():
    result = topic(ready_node(), METHODS, ["m"], 16.0)
    assert (result["points"], result["ready"], result["reason"]) == (18.0, True, None)
    for name in DIMENSIONS:
        weak = ready_node(dimensions=GOOD | {name: 0.5})
        result = topic(weak, METHODS, ["m"], 16.0)
        assert (result["points"], result["weakest"], result["reason"]) == (10.0, name, "weak")
    # Три отличных измерения не вытягивают непроверенное четвёртое
    partial = {k: v for k, v in GOOD.items() if k != "redaction"}
    result = topic(ready_node(dimensions=partial), METHODS, ["m"], 16.0)
    assert (result["points"], result["weakest"]) == (0.0, "redaction")
    assert result["dimensions"]["redaction"] is None


@pytest.mark.parametrize(
    "fields, reason",
    [
        ({"verified_answers": 1}, "unproven"),
        ({"recheck": {"reason": "x"}}, "recheck"),
        ({"calibration": {"left": 1}}, "school_grade"),
        ({"methods": {}}, "methods"),
        ({"methods": {"m": {"dimensions": dict(GOOD), "verified": 0}}}, "methods"),
    ],
)
def test_unproven_topic_stays_below_the_target(fields, reason):
    result = topic(ready_node(**fields), METHODS, ["m"], 16.0)
    assert (result["points"], result["ready"], result["reason"]) == (15.0, False, reason)


def test_weak_taught_method_pulls_the_topic_down():
    skill = {"dimensions": GOOD | {"methode": 0.6}, "verified": 1}
    assert topic(ready_node(methods={"m": skill}), METHODS, ["m"], 16.0)["points"] == 12.0
    # Метод, которого на уроках не было, контрольной не мешает
    assert topic(ready_node(methods={"m": skill}), METHODS, [], 16.0)["points"] == 18.0


@pytest.mark.parametrize("value, points, ready", [(0.8, 16.0, True), (0.7999, 15.0, False)])
def test_target_edge(value, points, ready):
    result = topic(ready_node(dimensions=GOOD | {"methode": value}), METHODS, [], 16.0)
    assert (result["points"], result["ready"]) == (points, ready)


def test_average_never_hides_an_unready_topic():
    strong = topic(ready_node(dimensions=dict.fromkeys(DIMENSIONS, 1.0)), METHODS, [], 16.0)
    weak = topic(ready_node(dimensions=GOOD | {"redaction": 0.7}), METHODS, [], 16.0)
    result = summary([strong, strong, strong, weak], 16.0)
    assert (result["points"], result["ready"]) == (15.0, False)
    assert result["weakest"] == "redaction"
    empty = summary([topic(node(), METHODS, [], 16.0)], 16.0)
    assert (empty["points"], empty["weakest"]) == (0.0, None)
    assert summary([], 16.0)["points"] is None


# --- контрольные и план ---


def test_phases():
    today = date(2026, 12, 1)

    def plan(days):
        found = phases(today + timedelta(days=days), today)
        return [(name, (a - today).days, (b - today).days) for name, a, b in found]

    assert plan(10) == [("gaps", 0, 4), ("flaw_hunt", 5, 7), ("boss", 8, 9)]
    assert plan(4) == [("gaps", 0, 0), ("flaw_hunt", 0, 1), ("boss", 2, 3)]
    assert plan(1) == [("gaps", 0, 0), ("flaw_hunt", 0, 0), ("boss", 0, 0)]
    assert plan(0) == []


async def test_test_covers_what_was_taught_since_the_last_one(study):  # noqa: F811
    hub = study(["pronote"])
    lessons = [
        lesson("Second degré", -30),
        lesson("DS n°1", -20, kind="test"),
        lesson("Suites : somme de termes", -12),
        lesson("Interro", -8, kind="test"),
        lesson("Dérivation", -3),
    ]
    tests = [exam("DS n°2", 10), exam("Interrogation", 4), exam("Contrôle : vecteurs", 20)]
    await hub.sync(pronote=taught(*lessons, records=tests))
    report = await hub.get("/readiness")
    assert (report["target"], report["out_of"]) == (16.0, 20)
    interro, ds, named = report["tests"]
    assert (interro["kind"], interro["since"]) == ("interro", day(-8))
    assert [t["concept"] for t in interro["topics"]] == ["derivation"]
    assert (ds["kind"], ds["since"], ds["days_left"]) == ("ds", day(-20), 10)
    assert [t["concept"] for t in ds["topics"]] == ["suites", "derivation"]
    assert (named["scope"], [t["concept"] for t in named["topics"]]) == ("announced", ["vecteurs"])
    assert (ds["points"], ds["ready"], ds["weakest"]) == (0.0, False, None)
    assert [p["phase"] for p in ds["plan"]] == ["gaps", "flaw_hunt", "boss"]
    assert [p["status"] for p in ds["plan"]] == ["today", "next", "next"]
    assert ds["plan"][1]["concepts"] == ["suites", "derivation"]
    maths = by_id(report["subjects"], "maths", "subject")
    assert (maths["basis"], len(maths["topics"]), maths["mastered"]) == ("cours", 3, 0)


async def test_ready_test(study):  # noqa: F811
    hub = study(["pronote"])
    await hub.sync(pronote=taught(lesson("Suites", -2), records=[exam()]))
    edit(hub, "suites", dimensions=dict(GOOD), verified_answers=2)
    (test,) = (await hub.get("/readiness"))["tests"]
    assert (test["points"], test["ready"]) == (18.0, True)
    assert (test["plan"][0]["phase"], test["plan"][0]["status"]) == ("gaps", "done")
    edit(hub, "suites", dimensions=GOOD | {"redaction": 0.6})
    (test,) = (await hub.get("/readiness"))["tests"]
    assert (test["points"], test["weakest"]) == (12.0, "redaction")
    assert test["plan"][0]["concepts"] == ["suites"] and test["plan"][0]["status"] == "today"


async def test_training_closes_the_phases(study, mock):  # noqa: F811
    hub = study(["pronote"])
    names = ("calcul_litteral", "equations", "fonctions", "suites")
    hub.master("maths", *names)
    lessons = [lesson("Suites", -2), lesson("Équations", -3)]
    await hub.sync(pronote=taught(*lessons, records=[exam(due=1)]))

    async def plan():
        (test,) = (await hub.get("/readiness"))["tests"]
        return {p["phase"]: (p["status"], p["concepts"]) for p in test["plan"]}

    assert (await plan())["flaw_hunt"] == ("today", ["equations", "suites"])
    for concept in ("suites", "equations"):
        mock.set(answer=STEP)
        body = {"subject": "maths", "concept": concept, "activity": "flaw_hunt"}
        step = (await hub.post("/step", **body)).json()
        assert step["activity"] == "flaw_hunt"
        mock.set(answer=grading(0.9))
        fields = {k: step[k] for k in ("subject", "concept", "step_id")}
        response = await hub.post("/answer", **fields, answer="R", error_tag="calcul")
        assert response.status_code == 200, response.text
        left = [] if concept == "equations" else ["equations"]
        assert (await plan())["flaw_hunt"] == ("today" if left else "done", left)

    assert (await plan())["boss"][0] == "today"
    mock.set(answer="<question>\nQ\n</question>\n<expected>\nE\n</expected>")
    boss = (await hub.post("/boss", subject="maths", concepts=["suites", "equations"])).json()
    picked = [c["id"] for c in boss["concepts"]]
    assert {"suites", "equations"} <= set(picked)
    scores = "\n".join(f"{c}: 0.9" for c in picked)
    mock.set(answer=f"<scores>\n{scores}\n</scores>\n<feedback>\nF\n</feedback>")
    await hub.post("/boss/answer", subject="maths", boss_id=boss["boss_id"], answer="R")
    assert (await plan())["boss"] == ("done", [])


async def test_target_grade_is_configurable(study, config_dir):  # noqa: F811
    path = config_dir / "study_subjects.yaml"
    path.write_text(path.read_text().replace("target_grade: 16.0", "target_grade: 19.0"))
    hub = study(["pronote"])
    await hub.sync(pronote=taught(lesson("Suites", -2), records=[exam()]))
    edit(hub, "suites", dimensions=dict(GOOD), verified_answers=2)
    report = await hub.get("/readiness")
    assert report["target"] == 19.0
    assert (report["tests"][0]["points"], report["tests"][0]["ready"]) == (18.0, False)


async def test_nothing_known(study):  # noqa: F811
    hub = study([])
    report = await hub.get("/readiness")
    assert (report["tests"], report["subjects"], report["grades"]) == ([], [], [])
    assert report["cours"]["status"] == "not_configured"


# --- оценки ---


@pytest.mark.parametrize(
    "text, tags",
    [
        ("Bonne rédaction, mais erreurs de calcul.", ["calcul"]),
        ("Cours non appris ; énoncé mal lu", ["definition", "lecture"]),
        ("Réponses pas bien justifiées", ["redaction"]),
        ("Hypothèses oubliées. Raisonnement incomplet", ["hypothese", "logique"]),
        ("Calcul littéral à revoir", []),  # это тема, а не ошибка в вычислениях
        ("Domaine de définition oublié", ["hypothese"]),
        ("Excellent travail", []),
    ],
)
def test_read_feedback(text, tags):
    assert read_feedback(text) == tags


async def test_grade_below_target_calibrates_the_topic(study, mock):  # noqa: F811
    hub = study(["pronote"])
    concepts = ("calcul_litteral", "equations", "suites", "fonctions")
    hub.master("maths", *concepts)
    report = await hub.sync(pronote=[grade(13.0, "DS suites", published=day(0))])
    assert report["events"] == [] and report["quarantine"] == 0  # 13/20 - не провал
    (entry,) = (await hub.get("/readiness"))["grades"]
    assert (entry["points"], entry["concepts"], entry["basis"]) == (13.0, ["suites"], "none")
    before = stored(hub, "suites")
    assert before["calibration"]["left"] == 2 and before["dimensions"]["methode"] == 0.9

    # Причина потерь: 4 балла из 7 за оформление, 3 за вычисления
    body = {"id": entry["id"], "losses": {"redaction": 4, "calcul": 3}}
    entry = (await hub.post("/grades", **body)).json()
    assert (entry["basis"], entry["losses"]) == ("teacher", {"redaction": 4, "calcul": 3})
    after = stored(hub, "suites")
    assert after["engine"]["error_tags"] == {"redaction": 1.0, "calcul": 0.75}
    assert after["dimensions"]["redaction"] < 0.9 and after["dimensions"]["methode"] < 0.9
    assert after["dimensions"]["terminologie"] == 0.9
    # Второй раз та же оценка не действует: ни повтором разбора, ни опросом
    await hub.post("/grades", **body)
    await hub.sync()
    assert stored(hub, "suites") == after

    # Закрытая тема снова первая в очереди, пока не доказан уровень цели
    mock.set(answer=STEP)
    step = (await hub.post("/step", subject="maths")).json()
    assert step["concept"] == "suites"
    for left in (1, None):
        mock.set(answer=grading(0.9))
        await answer(hub, step)
        calibration = stored(hub, "suites")["calibration"]
        assert (calibration and calibration["left"]) == left
        mock.set(answer=STEP)
        step = (await hub.post("/step", subject="maths")).json()
    assert step["concept"] != "suites"


async def test_good_old_and_absent_grades_do_nothing(study):  # noqa: F811
    hub = study(["pronote"])
    marks = [grade(16.0, "DS suites"), grade(None, "DS dérivation")]
    await hub.sync(pronote=[*marks, grade(8.0, "DS vecteurs", published=day(-80))])
    assert (await hub.get("/readiness"))["grades"] == []


async def test_corrected_grade_replaces_the_old_effect(study):  # noqa: F811
    hub = study(["pronote"])
    hub.master("maths", "suites")
    mark = grade(12.0, "DS suites", published=day(0))
    await hub.sync(pronote=[mark])
    (entry,) = (await hub.get("/readiness"))["grades"]
    await hub.post("/grades", id=entry["id"], losses={"calcul": 4})
    assert stored(hub, "suites")["engine"]["error_tags"] == {"calcul": 1.0}
    await hub.sync(pronote=[grade(17.0, "DS suites", published=day(0))])
    assert stored(hub, "suites")["calibration"] is None
    assert stored(hub, "suites")["engine"]["error_tags"] == {}


async def test_grade_without_a_topic_uses_the_lessons(study):  # noqa: F811
    hub = study(["pronote"])
    lessons = [
        lesson("Second degré", -30),
        lesson("DS n°1", -20, kind="test"),
        lesson("Suites", -12),
        lesson("DS n°2", -5, kind="test"),
        lesson("Dérivation", -3),
    ]
    mark = grade(12.0, "2nd devoir", published=day(-5))
    await hub.sync(pronote=taught(*lessons, records=[mark]))
    (entry,) = (await hub.get("/readiness"))["grades"]
    assert (entry["scope"], entry["concepts"]) == ("cours", ["suites"])


async def test_manual_grade_and_its_school_twin_count_once(study):  # noqa: F811
    hub = study(["pronote"])
    hub.master("maths", "suites")
    body = {"subject": "maths", "title": "DS", "grade": 6, "out_of": 10, "date": day(-1)}
    extra = {"concepts": ["suites"], "feedback": "Bonne rédaction, erreurs de calcul"}
    entry = (await hub.post("/grades", **body, **extra)).json()
    assert (entry["points"], entry["basis"], entry["losses"]) == (12.0, "feedback", {"calcul": 8.0})
    before = stored(hub, "suites")
    await hub.sync(pronote=[grade(12.0, "Devoir 3", published=day(0))])
    assert len((await hub.get("/readiness"))["grades"]) == 1
    assert stored(hub, "suites") == before

    low = {"subject": "maths", "title": "Interro", "grade": 4, "concepts": ["suites"]}
    await hub.post("/grades", **low)
    assert "4/20" in stored(hub, "suites")["recheck"]["reason"]


@pytest.mark.parametrize(
    "body, status",
    [
        ({"subject": "maths", "title": "DS"}, 422),
        ({"subject": "maths", "title": "DS", "grade": 21}, 422),
        ({"subject": "maths", "title": "DS", "grade": 12, "date": day(3)}, 422),
        ({"subject": "maths", "title": "DS", "grade": 12, "losses": {"calcul": 9}}, 422),
        ({"subject": "maths", "title": "DS", "grade": 12, "losses": {"inconnu": 1}}, 422),
        ({"subject": "maths", "title": "DS", "grade": 12, "concepts": ["forces"]}, 404),
        ({"subject": "cuisine", "title": "DS", "grade": 12}, 404),
        ({"id": "0" * 12, "feedback": "x"}, 404),
        ({"id": "0" * 12}, 422),
    ],
)
async def test_bad_grade_changes_nothing(study, body, status):  # noqa: F811
    hub = study([])
    assert (await hub.post("/grades", **body)).status_code == status
    assert not (hub.data / "sync" / "grades.json").exists()


async def test_history_only_raises_weights(study):  # noqa: F811
    """Причина угадана по прежним ошибкам: измерения она не снижает."""
    hub = study(["pronote"])
    hub.master("maths", "suites")
    await hub.sync(pronote=[grade(12.0, "DS suites", published=day(0))])
    (entry,) = (await hub.get("/readiness"))["grades"]
    await hub.post("/grades", id=entry["id"], losses={"calcul": 4})
    held = stored(hub, "suites")["dimensions"]
    await hub.sync(pronote=[grade(14.0, "DS suites n°2", published=day(0))])
    second = by_id((await hub.get("/readiness"))["grades"], "DS suites n°2", "title")
    assert (second["basis"], second["losses"]) == ("history", {"calcul": 6.0})
    assert stored(hub, "suites")["dimensions"] == held


async def test_boss_prefers_the_test_topics(study, mock):  # noqa: F811
    hub = study([])
    names = ("calcul_litteral", "equations", "fonctions", "droites", "suites", "probabilites")
    hub.master("maths", *names)
    mock.set(answer="<question>\nQ\n</question>\n<expected>\nE\n</expected>")
    body = {"subject": "maths", "concepts": ["forces"]}
    assert (await hub.post("/boss", **body)).status_code == 404
    boss = (await hub.post("/boss", subject="maths", concepts=["suites"])).json()
    assert "suites" in json.dumps(boss["concepts"])
