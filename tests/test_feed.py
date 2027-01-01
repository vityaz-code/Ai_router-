"""Лента языков: анимированные объяснения, поиск TikTok, порядок, срок хранения, запасной путь."""

import json
import logging

import pytest
import yaml
from conftest import ROOT, write_quotas
from language_feed import load_feed_config, mix, parse_frames, rank_videos, stated_level
from test_languages import turn
from test_study import study  # noqa: F401
from test_study_modes import clock  # noqa: F401
from video_search import Candidate, ResearchApi, SearchError, VideoQuery, load_search, parse_video

SPEC = """<title>
Quiero: чего я хочу
</title>
<frames>
appear | Quiero agua | - | Я хочу воды
build | Quiero un café | Quiero | quiero = я хочу
highlight | Quiero un café | un café | дальше предмет
</frames>"""


def candidate(number, caption="", tags=(), created=0):
    url = f"https://www.tiktok.com/@prof/video/{number}"
    return Candidate(str(number), url, "prof", caption, tuple(tags), created)


class FakeSearch:
    name = "fake"

    def __init__(self, *results):
        self.results, self.queries = list(results), []

    async def search(self, query):
        self.queries.append(query)
        result = self.results.pop(0) if self.results else []
        if isinstance(result, Exception):
            raise result
        return result


@pytest.fixture
def feed(study, monkeypatch):  # noqa: F811
    def start(search=None):
        monkeypatch.setattr("app.load_search", lambda *_: search)
        return study()

    return start


async def animate(hub, mock, code="es", answer=SPEC, modes=None, **body):
    mock.set(modes, answer=answer)
    response = await hub.post("/languages/feed/animation", language=code, **body)
    assert response.status_code == 200, response.text
    return response.json()


async def show(hub, code="es"):
    response = await hub.client.get(f"/languages/feed/{code}")
    assert response.status_code == 200, response.text
    return response.json()


def kinds(shown):
    return [item["type"] for item in shown["items"]]


# --- animation_spec ---


async def test_animation_is_checked_cached_and_metered(feed, mock):
    hub = feed()
    empty = await show(hub)
    assert (empty["items"], empty["next"]["item"]) == ([], "ser_presentarse")
    assert mock.calls() == [] and hub.state.used() == 0  # просмотр квоту не тратит

    result = await animate(hub, mock)
    assert (result["status"], result["verification"], result["provider"]) == (
        "animation", "verified", "claude",
    )  # fmt: skip
    assert mock.apis() == ["anthropic", "gemini"]
    sent = json.dumps(mock.calls()[0]["body"], ensure_ascii=False)
    assert "Уровень CEFR: A1" in sent and "Soy…" in sent
    assert hub.state.track_used("languages") == hub.state.used() == 200

    shown = await show(hub)
    (card,) = shown["items"]
    assert card == result["card"] | {"kind": "new", "gap": "unseen", "ttl_seconds": card["ttl_seconds"]}
    assert (card["type"], card["item"], card["level"]) == (
        "animation_spec",
        "ser_presentarse",
        "A1",
    )
    assert card["animation_spec"]["version"] == 1
    assert [f["motion"] for f in card["animation_spec"]["frames"]] == [
        "appear",
        "build",
        "highlight",
    ]
    # Просмотр не доказывает знания
    assert (await hub.get("/languages"))["languages"][0]["items"][0]["mastery"] == 0
    assert not (hub.data / "diaries" / "lang_es").exists()


async def test_unverified_and_disputed_animation(feed, mock):
    hub = feed()
    result = await animate(hub, mock, modes={"gemini": "500"})
    assert result["verification"] == result["card"]["verification"] == "[UNVERIFIED]"
    # Сомнение самой модели важнее согласия проверяющего
    result = await animate(
        hub, mock, answer=SPEC.replace("Я хочу воды", "Я хочу воды [UNVERIFIED]")
    )
    assert result["card"]["verification"] == "[UNVERIFIED]"
    before = await show(hub)

    mock.set(answer=SPEC, verdict="VERDICT: ISSUES\n- так не говорят")
    disputed = (await hub.post("/languages/feed/animation", language="es")).json()
    assert (disputed["status"], disputed["card"]) == ("disputed", None)
    assert "так не говорят" in disputed["answer_check"]["notes"]
    assert [i["id"] for i in (await show(hub))["items"]] == [i["id"] for i in before["items"]]


async def test_incomplete_animation_is_not_stored(feed, mock):
    hub = feed()
    for answer in ("просто текст", SPEC.replace("|", "/")):
        mock.set(answer=answer)
        assert (await hub.post("/languages/feed/animation", language="es")).status_code == 502
    assert (await show(hub))["items"] == []


def test_frames_are_sanitized():
    text = "\n".join(
        [
            "- `build` | Quiero agua | quiero | a",  # выделения нет в тексте
            "spin | Hay | Hay | b",  # неизвестное движение
            "highlight | Hay | - | c",  # выделять нечего
            f"appear | {'x' * 500} | - | d",
            "appear | мало полей",
        ]
        + ["appear | Hola | - | e"] * 9
    )
    frames = parse_frames(text)
    assert len(frames) == 8 and all(1500 <= f["ms"] <= 8000 for f in frames)
    assert [(f["motion"], f["highlight"]) for f in frames[:3]] == [
        ("build", None), ("appear", "Hay"), ("appear", None),
    ]  # fmt: skip


async def test_animation_follows_i_plus_1_and_does_not_repeat(feed, mock, clock):  # noqa: F811
    hub = feed()
    # Закрытая конструкция заменяется той, что нужна раньше
    assert (await animate(hub, mock, item="me_pone"))["item"] == "ser_presentarse"
    await turn(hub, mock, "es")
    items = [(await animate(hub, mock))["item"] for _ in range(2)]
    assert items == ["querer", "hay"]
    # Наступил срок повторения - объяснение поднимается первым
    clock.forward(days=1)
    shown = await show(hub)
    assert [(i["item"], i["kind"]) for i in shown["items"]] == [
        ("ser_presentarse", "due"), ("querer", "new"), ("hay", "new"),
    ]  # fmt: skip


async def test_animation_ttl(feed, mock, clock):  # noqa: F811
    hub = feed()
    await animate(hub, mock)
    clock.forward(days=13)
    (card,) = (await show(hub))["items"]
    assert 0 < card["ttl_seconds"] <= 86_400
    clock.forward(days=1, seconds=1)
    assert (await show(hub))["items"] == []
    await animate(hub, mock, item="ser_presentarse")
    assert len((await show(hub))["items"]) == 1


async def test_sublimit_covers_the_feed(feed, mock, config_dir):
    write_quotas(config_dir, 250_000)  # языкам 35 000: на объяснение с проверкой не хватает
    hub = feed()
    spent = hub.state.reserve(0, 0, 10**9, "languages", 10**9)
    hub.state.record(spent, "test", 30_000)
    mock.set(answer=SPEC)
    response = await hub.post("/languages/feed/animation", language="es")
    assert response.status_code == 429 and "languages token quota" in response.json()["detail"]
    assert (await show(hub))["items"] == []  # сама лента открывается


# --- порядок ---


def test_mix_keeps_animations_first():
    def order(animations, videos):
        found = mix([{"t": "A"}] * animations, [{"t": "V"}] * videos)
        return "".join(item["t"] for item in found)

    assert order(5, 9) == "AAVAAVAV"
    assert order(4, 9) == "AAVAAV"
    assert (order(1, 3), order(3, 1), order(3, 0), order(0, 3), order(0, 0)) == (
        "AV", "AAVA", "AAA", "V", "",
    )  # fmt: skip


def test_videos_are_ranked_by_level_then_date():
    found = [
        candidate(1, "Verbo querer A2", created=9),
        candidate(2, "sin nivel", created=1),
        candidate(3, "sin nivel", created=5),
        candidate(4, "Nivel A1", created=2),
        candidate(5, "Subjuntivo B2", created=9),  # слишком далеко
        candidate(4, "Nivel A1", created=2),  # повтор
    ]
    assert [(v.id, s) for v, s in rank_videos(found, "A1", 9)] == [
        ("4", "A1"), ("3", None), ("2", None), ("1", "A2"),
    ]  # fmt: skip
    assert len(rank_videos(found, "A1", 2)) == 2


@pytest.mark.parametrize(
    "caption, tags, expected",
    [
        ("Español A1-A2", (), "A1"),
        ("B1/B2", (), "B1"),
        ("", ("a1",), "A1"),
        ("formula1 web2 A10", ("formula1",), None),
    ],
)
def test_stated_level(caption, tags, expected):
    assert stated_level(candidate(1, caption, tags), "A1") == expected


# --- поиск ---


async def test_videos_are_mixed_cached_and_expire(feed, mock, clock):  # noqa: F811
    found = [candidate(n, f"Video {n}", created=n) for n in range(1, 4)]
    search = FakeSearch(found, [])
    hub = feed(search)
    for _ in range(3):
        await animate(hub, mock)
        await turn(hub, mock, "es")
    shown = await show(hub)
    assert shown["tiktok"] == {"status": "ok"}
    assert kinds(shown) == ["animation_spec"] * 2 + ["tiktok_educational"] + ["animation_spec"] + [
        "tiktok_educational"
    ]
    video = shown["items"][2]
    assert video["source_url"] == "https://www.tiktok.com/@prof/video/3"
    assert (video["language"], video["level"], video["level_source"]) == ("es", "A1", "query")
    assert video["verification"] == "[UNVERIFIED]" and "#aprenderespanol" in video["query"]
    assert video["ttl_seconds"] == 86_400

    clock.forward(hours=23)
    await show(hub)
    assert len(search.queries) == 1  # из кэша
    clock.forward(hours=2)
    shown = await show(hub)  # срок вышел, новый поиск пуст
    assert shown["tiktok"] == {"status": "empty"}
    assert set(kinds(shown)) == {"animation_spec"}
    await show(hub)
    assert len(search.queries) == 2  # пустой результат тоже кэшируется


@pytest.mark.parametrize("status", ["auth_error", "rate_limited", "unavailable"])
async def test_failed_search_leaves_animations(feed, mock, clock, status):  # noqa: F811
    search = FakeSearch(SearchError(status), [candidate(1, "A1")])
    hub = feed(search)
    await animate(hub, mock)
    shown = await show(hub)
    assert (kinds(shown), shown["tiktok"]) == (["animation_spec"], {"status": status})
    await show(hub, "fr")  # пауза общая: другой язык тоже не спрашивает
    assert len(search.queries) == 1
    clock.forward(minutes=61)
    assert kinds(await show(hub)) == ["animation_spec", "tiktok_educational"]


async def test_expired_videos_are_not_shown_when_search_fails(feed, mock, clock):  # noqa: F811
    hub = feed(FakeSearch([candidate(1)], SearchError("unavailable")))
    assert kinds(await show(hub)) == ["tiktok_educational"]
    clock.forward(hours=25)
    shown = await show(hub)
    assert (shown["items"], shown["tiktok"]["status"]) == ([], "unavailable")
    assert shown["next"]["item"] == "ser_presentarse"  # объяснение предлагается и здесь


async def test_daily_limit_of_searches(feed, clock, config_dir):  # noqa: F811
    path = config_dir / "study_feed.yaml"
    raw = yaml.safe_load(path.read_text())
    raw["tiktok"] |= {"daily_requests": 2}
    path.write_text(yaml.safe_dump(raw))
    search = FakeSearch()
    hub = feed(search)
    clock.time = clock.time.replace(hour=1)
    statuses = [(await show(hub, code))["tiktok"]["status"] for code in ("es", "fr", "en")]
    assert statuses == ["empty", "empty", "rate_limited"] and len(search.queries) == 2
    clock.forward(days=1)
    assert (await show(hub, "en"))["tiktok"]["status"] == "empty"


async def test_disabled_by_default_and_damaged_cache(study, mock):  # noqa: F811
    hub = study()  # боевой конфиг
    (hub.data / "feed").mkdir(parents=True)
    (hub.data / "feed" / "lang_es.json").write_text("{")
    shown = await show(hub)
    assert (shown["items"], shown["tiktok"]) == ([], {"status": "disabled"})
    assert mock.calls() == []
    assert (await hub.client.get("/languages/feed/de")).status_code == 422


# --- TikTok Research API ---

QUERY = VideoQuery("es", "A1", ("aprenderespanol", "learnspanish"), 5)


async def test_research_api_request(mock, monkeypatch, clock):  # noqa: F811
    for name in ("HTTP_PROXY", "HTTPS_PROXY", "http_proxy", "https_proxy", "ALL_PROXY"):
        monkeypatch.delenv(name, raising=False)
    good = {"id": 7386111312293610270, "username": "prof.ana", "create_time": 5,
            "video_description": "Hola\n\n A1", "hashtag_names": ["a1"]}  # fmt: skip
    mock.set(videos=[good, good | {"username": "../evil"}, {"id": "x"}])
    api = ResearchApi("KEY", "SECRET-T", mock.url)
    (video,) = await api.search(QUERY)
    assert video.url == "https://www.tiktok.com/@prof.ana/video/7386111312293610270"
    assert video.caption == "Hola A1"
    token, query = mock.calls()
    assert "grant_type=client_credentials" in token["body"]
    assert (query["secret"], query["cookies"]) == ("clt.mock", {})
    condition = query["body"]["query"]["and"][0]
    assert condition["field_values"] == ["aprenderespanol", "learnspanish"]
    assert query["body"]["end_date"] == f"{clock.time:%Y%m%d}"

    await api.search(QUERY)
    assert [c["api"] for c in mock.calls()].count("tiktok_token") == 1  # токен ещё действует
    clock.forward(hours=2)
    await api.search(QUERY)
    assert [c["api"] for c in mock.calls()].count("tiktok_token") == 2


@pytest.mark.parametrize(
    "modes, status",
    [
        ({"tiktok_token": "refused"}, "auth_error"),
        ({"tiktok": "401"}, "auth_error"),
        ({"tiktok": "429"}, "rate_limited"),
        ({"tiktok": "500"}, "unavailable"),
        ({"tiktok": "garbage"}, "invalid_response"),
    ],
)
async def test_research_api_failures_do_not_leak(mock, monkeypatch, caplog, modes, status):
    monkeypatch.setenv("NO_PROXY", "*")
    caplog.set_level(logging.DEBUG)
    mock.set(modes)
    with pytest.raises(SearchError) as error:
        await ResearchApi("KEY-T", "SECRET-T", mock.url).search(QUERY)
    assert error.value.status == status
    assert "SECRET-T" not in caplog.text + str(error.value) and "KEY-T" not in caplog.text


async def test_research_api_is_unreachable(monkeypatch):
    monkeypatch.setenv("NO_PROXY", "*")
    with pytest.raises(SearchError, match="unavailable"):
        await ResearchApi("K", "S", "http://127.0.0.1:1").search(QUERY)


def test_search_is_enabled_only_on_purpose():
    keys = {"TIKTOK_CLIENT_KEY": "K", "TIKTOK_CLIENT_SECRET": "SECRET-T"}
    assert load_search(keys, "none") is None
    assert load_search(keys, "research_api").name == "research_api"
    with pytest.raises(RuntimeError, match="STUDY_TIKTOK_CLIENT_KEY") as error:
        load_search(keys | {"TIKTOK_CLIENT_KEY": ""}, "research_api")
    assert "SECRET-T" not in str(error.value)
    assert parse_video({}) is None


def test_feed_config(tmp_path):
    source = ROOT / "config" / "study_feed.yaml"
    config = load_feed_config(source)
    assert config.tiktok.provider == "none"
    raw = yaml.safe_load(source.read_text())
    del raw["languages"]["en"]
    path = tmp_path / "feed.yaml"
    path.write_text(yaml.safe_dump(raw))
    with pytest.raises(RuntimeError, match="exactly"):
        load_feed_config(path)


async def test_feed_leaves_lessons_alone(feed, mock):
    hub = feed()
    await animate(hub, mock)
    step, result = await turn(hub, mock, "es", blocks={"corrections": "a => b"})
    assert step["item"] == "ser_presentarse" and result["status"] == "graded"
    assert "Quiero: чего" not in (hub.data / "srs" / "lang_es.json").read_text()
