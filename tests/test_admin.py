"""/v1/admin/*: права, отсутствие секретов в ответах, горячая замена, изоляция школы."""

import importlib.util
import stat
import sys

import pytest
from conftest import ROOT, SECRETS
from fastapi.testclient import TestClient
from test_stack import ADMIN_TOKEN, DEPARTMENTS, TOKENS, make_stack  # noqa: F401

ADMIN = {"Authorization": f"Bearer {ADMIN_TOKEN}"}
OAUTH = {
    "client_id": "cid-1",
    "client_secret": "SECRET-CS",
    "refresh_token": "SECRET-RT-0123456789-tail",
}
IMAP = {
    "host": "127.0.0.1",
    "port": 1,  # никто не слушает: unavailable без внешней сети
    "user": "v.dupont@example.com",
    "password": "SECRET-MAIL-PASSWORD",
    "senders": "@ac-paris.fr",
}
PRONOTE = {
    "url": "https://127.0.0.1:1/eleve.html",
    "username": "vdupont",
    "password": "SECRET-PRONOTE",
}
ENDPOINTS = [
    ("GET", "connections"),
    *(
        ("POST", f"providers/{p}{t}")
        for p in ("anthropic", "openai", "gemini")
        for t in ("", "/test")
    ),
    *(("POST", f"study/{s}{t}") for s in ("pronote", "classroom", "imap") for t in ("", "/test")),
]


@pytest.fixture
def stack(make_stack, mock, monkeypatch):  # noqa: F811
    monkeypatch.setenv("CLASSROOM_BASE_URL", mock.url)
    stack = make_stack()
    seen = []  # тексты всех ответов: ни в одном не должно быть секрета

    def post(path, body=None):
        response = stack.client.post(f"/v1/admin/{path}", json=body, headers=ADMIN)
        seen.append(response.text)
        return response

    def connections():
        response = stack.client.get("/v1/admin/connections", headers=ADMIN)
        assert response.status_code == 200, response.text
        seen.append(response.text)
        return response.json()

    stack.post, stack.connections = post, connections
    yield stack
    texts = seen + [p.read_text() for p in stack.tmp_path.glob("*.log")]
    for text in texts:
        assert "SECRET" not in text
        assert ADMIN_TOKEN not in text


def files(stack, department):
    return "".join(
        p.read_bytes().decode("latin-1")
        for p in (stack.tmp_path / f"state-{department}").rglob("*")
        if p.is_file()
    )


def test_department_tokens_are_forbidden(stack, mock):
    for method, path in [*ENDPOINTS, ("GET", "unknown"), ("POST", "connections")]:
        url = f"/v1/admin/{path}"
        for department in DEPARTMENTS:
            headers = stack.headers(department)
            response = stack.client.request(
                method, url, json={"api_key": "x" * 20}, headers=headers
            )
            assert response.status_code == 403, (department, method, path)
        assert stack.client.request(method, url).status_code == 401
        wrong = {"Authorization": f"Bearer {'w' * 40}"}
        assert stack.client.request(method, url, headers=wrong).status_code == 401
    assert mock.calls() == []
    assert not list(stack.tmp_path.glob("state-*/connections.json"))


def test_admin_token_does_not_open_departments(stack):
    for path in ("/v1/quota", "/v1/coding/projects", "/v1/study/subjects"):
        assert stack.client.get(path, headers=ADMIN).status_code == 401
    response = stack.client.post("/v1/chat/completions", json={}, headers=ADMIN)
    assert response.status_code == 401
    for path in ("..%2f..%2finternal%2fquota", "providers/claude", "study/mail", "study/pronote/x"):
        assert stack.post(path, {}).status_code == 404, path


def test_connections_show_status_without_secrets(stack):
    view = stack.connections()
    assert set(view["providers"]) == set(SECRETS)
    openai = view["providers"]["openai"]
    assert (openai["configured"], openai["status"]) == (True, "unchecked")
    assert set(openai["departments"]) == set(DEPARTMENTS)
    account = openai["departments"]["coding"]["accounts"][0]
    assert (account["name"], account["source"], account["hint"]) == ("main", "env", "…")
    assert account["updated_at"] is None
    assert view["study"] == {
        s: {"configured": False, "status": "not_configured"}
        for s in ("pronote", "classroom", "imap")
    }


def test_new_key_works_without_restart(stack, mock):
    # Ключи из .env отозваны: отвечает запасной провайдер
    mock.set({f"{SECRETS['anthropic']}-1": "401", f"{SECRETS['anthropic']}-2": "401"})
    assert stack.ask("coding").json()["model"] == "openai-codex"
    assert stack.connections()["providers"]["anthropic"]["status"] == "auth_error"

    pids = {d: p.pid for d, p in stack.processes.items()}
    saved = stack.post("providers/anthropic", {"api_key": " sk-ant-SECRET-from-the-phone "})
    assert saved.status_code == 200, saved.text
    account = saved.json()["departments"]["daily"]["accounts"][0]
    assert (account["name"], account["source"], account["hint"]) == ("app", "app", "…hone")
    assert account["updated_at"]

    # Все три отдела сразу берут новый ключ
    for department in ("coding", "study"):
        assert stack.ask(department).json()["model"] == "claude"
    used = {c["secret"] for c in mock.calls() if c["api"] == "anthropic"}
    assert "sk-ant-SECRET-from-the-phone" in used
    assert all(p.poll() is None and p.pid == pids[d] for d, p in stack.processes.items())

    for department in DEPARTMENTS:
        path = stack.tmp_path / f"state-{department}" / "connections.json"
        assert stat.S_IMODE(path.stat().st_mode) == 0o600


def test_provider_check(stack, mock):
    key = "sk-SECRET-openai-from-the-phone"
    stack.post("providers/openai", {"api_key": key})
    mock.set({key: "401"})
    result = stack.post("providers/openai/test").json()
    accounts = result["departments"]["coding"]["accounts"]
    assert [a["status"] for a in accounts] == ["auth_error", "ok", "ok"]
    assert "HTTP 401" in accounts[0]["detail"]
    assert accounts[0]["checked_at"]
    assert result["status"] == "ok"  # отдел работает на втором аккаунте
    assert all("model" in c["body"] and "input" not in c["body"] for c in mock.calls())
    assert stack.quota("coding")["used_tokens"] == 0  # проверка бесплатная

    mock.set({key: "429"})
    accounts = stack.post("providers/openai/test").json()["departments"]["daily"]["accounts"]
    assert accounts[0]["status"] == "rate_limit"
    mock.set()
    stack.post("providers/openai/test")
    assert stack.connections()["providers"]["openai"]["departments"]["daily"]["status"] == "ok"


def test_successful_check_ends_the_pause_after_rejection(stack, mock):
    mock.set({"anthropic": "401"})
    assert stack.ask("coding").json()["model"] == "openai-codex"
    mock.set()
    assert stack.ask("coding").json()["model"] == "openai-codex"  # ключи ещё отдыхают
    assert stack.post("providers/anthropic/test").json()["status"] == "ok"
    assert stack.ask("coding").json()["model"] == "claude"


def test_gemini_key_and_oauth(stack, mock):
    oauth = OAUTH | {"token_uri": f"{mock.url}/token", "quota_project_id": "project-1"}
    assert stack.post("providers/gemini", {"oauth": oauth}).status_code == 200
    saved = stack.post("providers/gemini", {"api_key": "AIza-SECRET-from-the-phone"}).json()
    accounts = saved["departments"]["study"]["accounts"]
    assert [(a["name"], a["kind"]) for a in accounts[:2]] == [
        ("app", "api_key"),
        ("app-oauth", "oauth"),
    ]
    mock.set({"AIza-SECRET-from-the-phone": "401"})
    result = stack.post("providers/gemini/test").json()
    accounts = result["departments"]["study"]["accounts"]
    assert [a["status"] for a in accounts[:2]] == ["auth_error", "ok"]
    assert "project-1" in {c.get("project") for c in mock.calls()}
    # Фактчекинг сразу переходит на OAuth
    assert stack.ask("coding").headers["x-fact-check"] == "verified"


@pytest.mark.parametrize(
    "path, body",
    [
        ("providers/openai", {}),
        ("providers/openai", {"api_key": "SECRET"}),  # слишком короткий
        ("providers/openai", {"api_key": "SECRET with spaces inside"}),
        ("providers/openai", {"api_key": ["SECRET-LIST"]}),
        ("providers/openai", {"api_key": "sk-SECRET-0123456789", "SECRET-FIELD": 1}),
        ("providers/openai", {"oauth": OAUTH}),
        ("providers/gemini", {"oauth": OAUTH | {"refresh_token": ""}}),
        ("study/pronote", {}),
        ("study/pronote", {"url": "https://x/", "password": "SECRET"}),
        ("study/pronote", PRONOTE | {"url": "http://SECRET-host/"}),
        ("study/pronote", PRONOTE | {"ent": "SECRET_ent"}),
        ("study/pronote", {"token": "SECRET-not-json"}),
        ("study/classroom", {"client_id": "SECRET"}),
        ("study/imap", IMAP | {"password": "SECRET\r\nA1 DELETE INBOX"}),
        ("study/imap", IMAP | {"senders": ""}),
    ],
)
def test_bad_input_is_rejected_without_echo(stack, path, body):
    response = stack.post(path, body)  # отсутствие SECRET в ответе проверяет fixture
    assert response.status_code == 422, response.text
    assert not list(stack.tmp_path.glob("state-*/connections.json"))


def test_school_secrets_stay_in_study(stack):
    assert stack.post("study/pronote", PRONOTE).json()["hint"] == "v…"
    assert stack.post("study/classroom", OAUTH).json()["hint"] == "…tail"
    imap = stack.post("study/imap", IMAP).json()
    assert (imap["hint"], imap["source"], imap["status"]) == ("v…@example.com", "app", "unchecked")
    for secret in (PRONOTE["password"], OAUTH["refresh_token"], IMAP["password"]):
        assert secret in files(stack, "study")
        for department in ("coding", "daily"):
            assert secret not in files(stack, department)
    for name in ("coding", "daily", "gateway"):
        log = (stack.tmp_path / f"{name}.log").read_text()
        assert "/internal/admin/study" not in log
    # У отделов coding и daily школьных маршрутов нет вовсе
    for department in ("coding", "daily"):
        response = stack.client.post(
            f"{stack.router_urls[department]}/internal/admin/study/imap", json=IMAP
        )
        assert response.status_code == 404


def test_school_check_and_hot_sync(stack, mock):
    study = stack.headers("study")
    assert stack.client.get("/v1/study/sync", headers=study).json()["status"] == "not_configured"
    stack.post("study/imap", IMAP)
    assert stack.post("study/imap/test").json()["status"] == "unavailable"
    stack.post("study/pronote", PRONOTE)
    assert stack.post("study/pronote/test").json()["status"] == "unavailable"

    revoked = OAUTH | {"refresh_token": "SECRET-old", "token_uri": f"{mock.url}/token-revoked"}
    stack.post("study/classroom", revoked)
    assert stack.post("study/classroom/test").json()["status"] == "auth_error"
    # Новые данные: прежний отказ к ним не относится
    fixed = stack.post("study/classroom", OAUTH | {"token_uri": f"{mock.url}/token"}).json()
    assert fixed["status"] == "unchecked"
    assert stack.post("study/classroom/test").json()["status"] == "ok"
    assert stack.connections()["study"]["classroom"]["status"] == "ok"
    # Обычная синхронизация уже пользуется ими, без перезапуска
    sources = stack.client.post("/v1/study/sync", json={}, headers=study).json()["sources"]
    assert {n: s["status"] for n, s in sources.items()} == {
        "pronote": "unavailable",
        "classroom": "ok",
        "mail": "unavailable",
    }


def test_saved_connections_survive_restart(stack):
    stack.post("providers/openai", {"api_key": "sk-SECRET-openai-from-the-phone"})
    stack.post("study/imap", IMAP)
    before = stack.connections()
    stack.restart("study")
    after = stack.connections()
    assert after == before
    assert after["study"]["imap"]["configured"]


def test_router_down(stack):
    stack.processes["study"].kill()
    stack.processes["study"].wait()
    view = stack.connections()
    assert view["providers"]["openai"]["departments"]["study"]["status"] == "router_unavailable"
    assert view["providers"]["openai"]["departments"]["coding"]["status"] == "unchecked"
    assert view["study"]["imap"] == {"configured": None, "status": "router_unavailable"}
    response = stack.post("providers/openai", {"api_key": "sk-SECRET-openai-from-the-phone"})
    assert response.status_code == 502
    assert "not done for: study" in response.json()["detail"]
    assert stack.post("study/imap", IMAP).status_code == 502


@pytest.mark.parametrize("token", ["", "short", TOKENS["study"]])
def test_admin_token_setup(config_dir, monkeypatch, token):
    """Пустой - управление выключено, короткий или совпавший с токеном отдела - ошибка запуска."""
    spec = importlib.util.spec_from_file_location("gateway_app", ROOT / "gateway" / "app.py")
    module = importlib.util.module_from_spec(spec)
    monkeypatch.setitem(sys.modules, "gateway_app", module)
    spec.loader.exec_module(module)
    env = {f"GATEWAY_TOKEN_{d.upper()}": t for d, t in TOKENS.items()}
    env |= {"CONFIG_DIR": str(config_dir), "ADMIN_TOKEN": token}
    if token:
        with pytest.raises(RuntimeError, match="ADMIN_TOKEN") as error:
            module.create_app(env)
        assert token not in str(error.value)
        return
    with TestClient(module.create_app(env)) as client:
        for value in ("", ADMIN_TOKEN):
            headers = {"Authorization": f"Bearer {value}"}
            response = client.get("/v1/admin/connections", headers=headers)
            assert response.status_code == 403
            assert "ADMIN_TOKEN" in response.json()["detail"]
