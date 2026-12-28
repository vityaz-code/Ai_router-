"""Router одного отдела: реальные SDK против мок-API."""

import asyncio
import json
import logging

import app as router_app
import dispatch
import httpx
import pytest
from app import create_app
from conftest import ACCOUNT_ENV, ROOT, SECRETS, base_env, write_quotas
from dispatch import INCONCLUSIVE, UNVERIFIED, parse_verdict
from settings import load_settings
from state import State

PRIMARY = {"coding": "coding_primary", "study": "study_explain", "daily": "daily_fast"}


@pytest.fixture
def make_router(mock, config_dir, tmp_path, monkeypatch):
    for key, value in base_env(mock.url).items():
        monkeypatch.setenv(key, value)
    for name in ("HTTP_PROXY", "HTTPS_PROXY", "http_proxy", "https_proxy", "ALL_PROXY"):
        monkeypatch.delenv(name, raising=False)
    apps = []

    def make(department="coding", accounts=ACCOUNT_ENV):
        state = tmp_path / department
        state.mkdir(exist_ok=True)
        env = {
            "DEPARTMENT": department,
            "CONFIG_DIR": str(config_dir),
            "DEPARTMENT_DIR": str(ROOT / "departments" / department),
            "STATE_DIR": str(state),
            **accounts,
        }
        app = create_app(env)
        apps.append(app)
        return Router(app, department)

    yield make
    for app in apps:
        app.state.router_state.close()


class Router:
    def __init__(self, app, department):
        self.state = app.state.router_state
        self.department = department
        self.client = httpx.AsyncClient(
            transport=httpx.ASGITransport(app), base_url="http://router", timeout=30
        )

    async def ask(self, role=None, headers=None, **body):
        body.setdefault("messages", [{"role": "user", "content": "вопрос"}])
        return await self.client.post(
            "/v1/chat/completions",
            json=body,
            headers={
                "X-Department": self.department,
                "X-Role": role or PRIMARY[self.department],
                **(headers or {}),
            },
        )


def parse_sse(response):
    assert response.headers["content-type"].startswith("text/event-stream")
    lines = [x[6:] for x in response.text.splitlines() if x.startswith("data: ")]
    assert lines[-1] == "[DONE]"
    return [json.loads(x) for x in lines[:-1]]


def content(response):
    return response.json()["choices"][0]["message"]["content"]


def stream_text(chunks):
    return "".join(c["choices"][0]["delta"].get("content", "") for c in chunks if c.get("choices"))


# --- роли и fallback ---


@pytest.mark.parametrize(
    ("department", "failing", "expected"),
    [
        ("coding", [], "claude"),
        ("coding", ["anthropic"], "openai-codex"),
        ("study", [], "claude"),
        ("study", ["anthropic"], "openai"),
        ("study", ["anthropic", "openai"], "gemini"),
        ("daily", [], "openai-mini"),
        ("daily", ["openai"], "gemini-flash"),
        ("daily", ["openai", "gemini"], "claude-haiku"),
    ],
)
@pytest.mark.parametrize("stream", [False, True])
async def test_role_chain(make_router, mock, department, failing, expected, stream):
    mock.set({api: "429" for api in failing})
    response = await make_router(department).ask(stream=stream)
    assert response.status_code == 200
    if stream:
        chunks = parse_sse(response)
        assert {c["model"] for c in chunks} == {expected}
        assert stream_text(chunks).endswith("answer")
    else:
        assert response.json()["model"] == expected


async def test_roles_are_limited_to_departments(make_router):
    for department, foreign in (
        ("coding", "study_explain"),
        ("study", "daily_fast"),
        ("daily", "coding_primary"),
    ):
        assert (await make_router(department).ask(foreign)).status_code == 403


async def test_prompt_reaches_provider(make_router, mock):
    messages = [
        {"role": "system", "content": "свой system"},
        {"role": "user", "content": [{"type": "text", "text": "вопрос"}]},
    ]
    await make_router().ask(messages=messages, max_tokens=50, temperature=0.3)
    body = mock.calls()[0]["body"]
    assert "Диспетчер отдела coding" in body["system"] and "свой system" in body["system"]
    assert body["messages"] == [{"role": "user", "content": "вопрос"}]
    assert body["max_tokens"] == 50
    assert "temperature" not in body


# --- ротация аккаунтов ---


async def test_429_rotates_account_and_remembers_cooldown(make_router, mock):
    router = make_router()
    mock.set({f"{SECRETS['anthropic']}-1": "429"})
    assert (await router.ask()).json()["model"] == "claude"
    secrets = [c["secret"] for c in mock.calls() if c["api"] == "anthropic"]
    assert secrets == [f"{SECRETS['anthropic']}-1", f"{SECRETS['anthropic']}-2"]

    # Первый аккаунт отдыхает, в том числе после перезапуска router.
    mock.set()
    assert (await make_router().ask()).json()["model"] == "claude"
    secrets = [c["secret"] for c in mock.calls() if c["api"] == "anthropic"]
    assert secrets == [f"{SECRETS['anthropic']}-2"]


async def test_new_key_is_not_blocked_by_old_cooldown(make_router, mock):
    mock.set({"anthropic": "401"})
    accounts = {**ACCOUNT_ENV, "ANTHROPIC_ACCOUNTS": "main=old-key"}
    assert (await make_router(accounts=accounts).ask()).json()["model"] == "openai-codex"
    mock.set()
    accounts["ANTHROPIC_ACCOUNTS"] = "main=new-key"
    assert (await make_router(accounts=accounts).ask()).json()["model"] == "claude"


async def test_server_error_is_retried_once_then_falls_back(make_router, mock):
    mock.set({"anthropic": "500"})
    assert (await make_router().ask()).json()["model"] == "openai-codex"
    assert mock.apis() == ["anthropic", "anthropic", "openai", "gemini"]


async def test_all_providers_down(make_router, mock):
    router = make_router()
    mock.set({"anthropic": "429", "openai": "429"})
    for stream in (False, True):
        response = await router.ask(stream=stream)
        assert response.status_code == 503
        assert 0 < int(response.headers["retry-after"]) <= 30
    mock.set({"anthropic": "400", "openai": "400"})
    router.state.db.execute("DELETE FROM cooldowns")
    assert (await router.ask()).status_code == 400
    assert router.state.reserved() == 0


async def test_no_accounts(make_router):
    assert (await make_router(accounts={}).ask()).status_code == 503


async def test_gemini_oauth_account(make_router, mock):
    oauth = {
        "client_id": "id", "client_secret": "cs", "refresh_token": "rt",
        "quota_project_id": "project-1", "token_uri": f"{mock.url}/token",
    }  # fmt: skip
    router = make_router("daily", {"GEMINI_OAUTH_ACCOUNTS": json.dumps({"work": oauth})})
    response = await router.ask("fact_check")
    assert response.json()["fact_check"]["status"] == "checked"
    token_call, call = mock.calls()
    assert "refresh_token=rt" in token_call["body"]
    assert call["secret"] == "mock-access-token"
    assert call["project"] == "project-1"

    await router.ask("fact_check")
    assert mock.apis().count("oauth") == 1  # токен переиспользуется

    # Отозванный refresh token - сбой аккаунта, а не падение router
    oauth["token_uri"] = f"{mock.url}/token-revoked"
    router = make_router("daily", {"GEMINI_OAUTH_ACCOUNTS": json.dumps({"bad": oauth})})
    assert content(await router.ask("fact_check")) == UNVERIFIED


# --- фактчекинг ---


@pytest.mark.parametrize("mode", ["429", "500", "401", "400", "cut"])
@pytest.mark.parametrize("department", ["coding", "study", "daily"])
async def test_direct_check_never_substitutes_gemini(make_router, mock, mode, department):
    mock.set({"gemini": mode})
    response = await make_router(department).ask("fact_check")
    assert response.status_code == 200
    assert response.headers["x-fact-check"] == "unverified"
    assert response.json()["fact_check"]["reason"] == "gemini_unavailable"
    assert content(response) == UNVERIFIED
    assert response.json()["model"] == "gemini"
    assert set(mock.apis()) == {"gemini"}


async def test_direct_check_uses_gemini_with_search(make_router, mock):
    response = await make_router().ask("fact_check")
    assert response.headers["x-fact-check"] == "checked"
    assert content(response) == "gemini answer"
    assert mock.calls()[0]["body"]["tools"] == [{"googleSearch": {}}]


@pytest.mark.parametrize("stream", [False, True])
@pytest.mark.parametrize("department", ["coding", "study"])
async def test_mandatory_check_marks_answer_when_gemini_is_down(
    make_router, mock, department, stream
):
    mock.set({"gemini": "429"})
    # Клиент не может отключить обязательную проверку.
    response = await make_router(department).ask(headers={"X-Fact-Check": "false"}, stream=stream)
    assert response.status_code == 200
    if stream:
        chunks = parse_sse(response)
        assert response.headers["x-fact-check"] == "in-stream"
        assert stream_text(chunks) == f"claude answer\n\n{UNVERIFIED}"
        assert chunks[-1]["fact_check"]["status"] == "unverified"
        assert chunks[-1]["choices"][0]["finish_reason"] == "stop"
    else:
        assert response.headers["x-fact-check"] == "unverified"
        assert content(response) == f"claude answer\n\n{UNVERIFIED}"


async def test_check_results(make_router, mock):
    router = make_router()
    response = await router.ask()
    assert response.headers["x-fact-check"] == "verified"
    assert content(response) == "claude answer"
    checked = json.dumps(mock.calls()[-1]["body"], ensure_ascii=False)
    assert "вопрос" in checked and "claude answer" in checked

    mock.set(verdict="VERDICT: ISSUES\n- дата неверна")
    response = await router.ask()
    assert response.headers["x-fact-check"] == "disputed"
    assert "дата неверна" in content(response)

    mock.set(verdict="VERDICT: UNSURE")
    assert INCONCLUSIVE in content(await router.ask())

    mock.set(verdict="похоже, всё хорошо")
    response = await router.ask()
    assert response.json()["fact_check"]["reason"] == "invalid_verdict"
    assert UNVERIFIED in content(response)


async def test_truncated_check_is_not_a_verdict(make_router, mock):
    router = make_router("coding")
    mock.set({"gemini": "length"})
    body = (await router.ask()).json()
    assert body["fact_check"]["reason"] == "incomplete"
    assert content_of(body).endswith(INCONCLUSIVE)
    # Найденные ошибки действительны, даже если их список оборван
    mock.set({"gemini": "length"}, verdict="VERDICT: ISSUES\n- ошибка")
    assert (await router.ask()).json()["fact_check"]["status"] == "disputed"
    mock.set({"gemini": "length"})
    body = (await router.ask("fact_check")).json()
    assert body["fact_check"]["status"] == "unverified"
    assert body["choices"][0]["finish_reason"] == "length"


def content_of(body):
    return body["choices"][0]["message"]["content"]


async def test_daily_check_is_optional(make_router, mock):
    router = make_router("daily")
    assert (await router.ask()).headers["x-fact-check"] == "skipped"
    assert mock.apis() == ["openai"]
    response = await router.ask(headers={"X-Fact-Check": "true"})
    assert response.headers["x-fact-check"] == "verified"


@pytest.mark.parametrize(
    ("text", "status"),
    [
        ("**VERDICT: OK**", "verified"),
        ("VERDICT: ISSUES\nx", "disputed"),
        ("VERDICT: OKAY?", "unverified"),
        ("Ответ верный. VERDICT: OK", "unverified"),
        ("", "unverified"),
    ],
)
def test_parse_verdict(text, status):
    assert parse_verdict(text).status == status


# --- streaming ---


async def test_stream_format(make_router):
    response = await make_router().ask(stream=True, stream_options={"include_usage": True})
    chunks = parse_sse(response)
    assert chunks[0]["choices"][0]["delta"] == {"role": "assistant", "content": "claude "}
    assert chunks[-1]["choices"] == []
    assert chunks[-1]["usage"]["total_tokens"] == 200  # ответ и проверка
    assert len({c["id"] for c in chunks}) == 1


async def test_silent_provider_is_replaced_in_a_stream(make_router, mock, monkeypatch):
    monkeypatch.setattr(dispatch, "FIRST_EVENT_TIMEOUT", 0.3)
    router = make_router("daily")
    mock.set({"openai": "hang"})
    response = await asyncio.wait_for(router.ask(stream=True), 5)
    assert {c["model"] for c in parse_sse(response)} == {"gemini-flash"}
    assert mock.apis() == ["openai", "gemini"]  # молчащего второй раз не спрашивают
    assert router.state.reserved() == 0


async def test_stream_opens_while_the_last_provider_is_silent(make_router, mock, monkeypatch):
    """Заменить некем: ждём дальше, но телефон получает keepalive, а не тишину."""
    monkeypatch.setattr(dispatch, "FIRST_EVENT_TIMEOUT", 0.2)
    monkeypatch.setattr(router_app, "KEEPALIVE_SECONDS", 0.2)
    router = make_router("daily")
    mock.set({"openai": "500", "gemini": "500", "anthropic": "hang"})
    lines = []

    async def read():
        await router.ask(stream=True)

    task = asyncio.create_task(read())
    original = router_app.sse

    async def spy(*args):
        async for line in original(*args):
            lines.append(line)
            yield line

    monkeypatch.setattr(router_app, "sse", spy)
    await asyncio.sleep(3)
    assert not task.done()
    assert lines[0] == ": started\n\n" and ": keepalive\n\n" in lines
    task.cancel()
    await asyncio.gather(task, return_exceptions=True)


async def test_break_in_the_middle(make_router, mock):
    router = make_router()
    mock.set({"anthropic": "cut"})
    # Поток: часть текста уже у клиента, поэтому явная ошибка, а не склейка двух ответов.
    chunks = parse_sse(await router.ask(stream=True))
    assert stream_text(chunks) == "claude "
    assert chunks[-1]["error"]["code"] == "provider_failed"
    # Без потока частичный ответ отбрасывается, отвечает fallback.
    response = await router.ask()
    assert response.json()["model"] == "openai-codex"
    assert content(response) == "openai answer"
    assert router.state.reserved() == 0


async def test_direct_check_broken_in_the_middle_of_stream(make_router, mock):
    mock.set({"gemini": "cut"})
    chunks = parse_sse(await make_router().ask("fact_check", stream=True))
    assert stream_text(chunks) == f"gemini \n\n{UNVERIFIED}"
    assert chunks[-1]["fact_check"]["status"] == "unverified"


# --- квоты ---


async def test_usage_is_recorded_and_survives_restart(make_router):
    router = make_router()
    await router.ask()
    assert router.state.used_by_provider() == {"claude": 100, "gemini": 100}
    assert router.state.reserved() == 0
    assert make_router().state.used() == 200


async def test_shares_limit_departments(make_router, config_dir, mock):
    write_quotas(config_dir, 100_000)
    for department, share in (("coding", 50_000), ("study", 35_000), ("daily", 15_000)):
        router = make_router(department)
        quota = (await router.client.get("/internal/quota")).json()
        assert quota["share_tokens"] == share

        reservation = router.state.reserve(0, 0, share)
        router.state.record(reservation, "test", share - 1000)
        router.state.release(reservation)
        assert (await router.ask(max_tokens=16)).status_code == 200  # остаток ещё есть
        response = await router.ask(max_tokens=1000)
        assert response.status_code == 429, department
        assert router.state.used() <= share


async def test_quota_exhausted_means_unverified(make_router, config_dir, mock):
    write_quotas(config_dir, 20_000)  # coding: 10 000
    router = make_router()
    # На ответ хватает, на проверку (8000 + ответ) уже нет.
    response = await router.ask(max_tokens=3000)
    assert response.json()["fact_check"]["reason"] == "quota_exhausted"
    assert content(response).endswith(UNVERIFIED)
    response = await router.ask("fact_check")
    assert response.status_code == 200
    assert response.json()["fact_check"]["status"] == "checked"
    router.state.record(router.state.reserve(0, 0, 0), "test", 10_000)
    mock.set()
    for stream in (False, True):
        response = await router.ask("fact_check", stream=stream)
        assert response.status_code == 200
        assert UNVERIFIED in (stream_text(parse_sse(response)) if stream else content(response))
    assert mock.calls() == []


async def test_parallel_requests_cannot_overspend(make_router, config_dir):
    write_quotas(config_dir, 100_000)  # daily: 15 000
    router = make_router("daily")
    responses = await asyncio.gather(*(router.ask(max_tokens=4000) for _ in range(6)))
    codes = sorted(r.status_code for r in responses)
    assert codes == [200, 200, 200, 429, 429, 429]


def test_unclaimed_reservation_expires(tmp_path, monkeypatch):
    state = State(tmp_path)
    reservation_id = state.park(state.reserve(100, 0, 1000))
    assert state.reserved() == 100
    monkeypatch.setattr("state.UNCLAIMED_RESERVATION_SECONDS", -1)
    assert state.reserved() == 0
    assert state.claim(reservation_id) is None


# --- запросы, секреты, конфиг ---


@pytest.mark.parametrize(
    ("body", "code"),
    [
        ({"tools": [{"type": "function"}]}, 400),
        ({"messages": [{"role": "assistant", "content": "x"}]}, 400),
        ({"messages": [{"role": "user", "content": " "}]}, 400),
        ({"messages": [{"role": "user", "content": [{"type": "image_url"}]}]}, 422),
        ({"n": 2}, 422),
        ({"messages": []}, 422),
    ],
)
async def test_unsupported_requests(make_router, mock, body, code):
    assert (await make_router().ask(**body)).status_code == code
    assert mock.calls() == []


@pytest.mark.parametrize("mode", ["429", "500", "401", "400", "cut"])
async def test_secrets_do_not_leak(make_router, mock, caplog, mode):
    caplog.set_level(logging.INFO)
    router = make_router()
    mock.set({"anthropic": mode, "openai": mode, "gemini": mode})
    texts = [(await router.ask(stream=s)).text for s in (False, True)]
    texts.append((await router.ask("fact_check")).text)
    dump = "\n".join([*texts, caplog.text, *router.state.db.iterdump()])
    assert "anthropic/main" in caplog.text
    assert not [s for s in SECRETS.values() if s in dump]


@pytest.mark.parametrize(
    "env",
    [
        {"OPENAI_ACCOUNTS": "sk-SECRET"},
        {"OPENAI_ACCOUNTS": "a=sk-SECRET,a=sk-SECRET2"},
        {"GEMINI_OAUTH_ACCOUNTS": '{"a": {"refresh_token": "SECRET"}}'},
        {"GEMINI_OAUTH_ACCOUNTS": "SECRET"},
    ],
)
def test_bad_accounts_are_rejected_without_leak(config_dir, env):
    base = {
        "DEPARTMENT": "coding",
        "CONFIG_DIR": str(config_dir),
        "DEPARTMENT_DIR": str(ROOT / "departments" / "coding"),
    }
    with pytest.raises(RuntimeError) as error:
        load_settings(base | env)
    assert "SECRET" not in str(error.value)


def test_fact_check_fallback_is_forbidden(config_dir):
    path = config_dir / "routing_tiers.yaml"
    path.write_text(path.read_text().replace("fallback: []", "fallback: [claude]", 1))
    env = {"DEPARTMENT": "coding", "CONFIG_DIR": str(config_dir)}
    with pytest.raises(RuntimeError, match="fact_check|google_search"):
        load_settings(env)
