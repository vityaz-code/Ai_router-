"""Gateway и три router отдельными процессами: изоляция, burst, SSE сквозь оба слоя."""

import json
import time
from concurrent.futures import ThreadPoolExecutor

import httpx
import pytest
from conftest import ACCOUNT_ENV, ROOT, base_env, free_port, start_server, wait_ready, write_quotas

DEPARTMENTS = ("coding", "study", "daily")
TOKENS = {d: f"{d}-token-".ljust(40, "x") for d in DEPARTMENTS}
ADMIN_TOKEN = "admin-token-".ljust(40, "x")
ROLES = {"coding": "coding_primary", "study": "study_explain", "daily": "daily_fast"}


class Stack:
    def __init__(self, url, tmp_path, processes, router_urls, start):
        self.url, self.tmp_path, self.processes = url, tmp_path, processes
        self.router_urls, self.start = router_urls, start
        self.client = httpx.Client(base_url=url, trust_env=False, timeout=30)

    def headers(self, department, **extra):
        return {
            "Authorization": f"Bearer {TOKENS[department]}",
            "X-Role": ROLES[department],
            **extra,
        }

    def ask(self, department, headers=None, **body):
        body.setdefault("messages", [{"role": "user", "content": "x"}])
        return self.client.post(
            "/v1/chat/completions", json=body, headers=self.headers(department, **(headers or {}))
        )

    def restart(self, department):
        self.processes[department].terminate()
        self.processes[department].wait()
        self.start(department)
        wait_ready(self.router_urls[department], self.processes[department])

    def quota(self, department):
        return self.client.get("/v1/quota", headers=self.headers(department)).json()


@pytest.fixture
def make_stack(mock, config_dir, tmp_path):
    processes = {}

    def make(**quotas):
        if quotas:
            write_quotas(config_dir, **quotas)
        ports = {d: free_port() for d in DEPARTMENTS}
        urls = {d: f"http://127.0.0.1:{p}" for d, p in ports.items()}
        env = base_env(mock.url) | {"CONFIG_DIR": str(config_dir)}
        router_env = {}
        for department in DEPARTMENTS:
            state = tmp_path / f"state-{department}"
            state.mkdir()
            router_env[department] = (
                env
                | ACCOUNT_ENV
                | {
                    "DEPARTMENT": department,
                    "DEPARTMENT_DIR": str(ROOT / "departments" / department),
                    "STATE_DIR": str(state),
                }
            )
        for name in ("workspaces", "diaries"):
            (tmp_path / name).mkdir()
            router_env["coding"][f"{name.upper()}_DIR"] = str(tmp_path / name)
        router_env["study"]["DATA_DIR"] = str(tmp_path / "data")

        def start(department):
            args = ["--factory", "app:create_app", "--app-dir", str(ROOT / "router")]
            log = tmp_path / f"{department}.log"
            processes[department] = start_server(
                args, ports[department], router_env[department], log
            )

        for department in DEPARTMENTS:
            start(department)
        gateway_port = free_port()
        gateway_env = env | {f"GATEWAY_TOKEN_{d.upper()}": t for d, t in TOKENS.items()}
        gateway_env["ADMIN_TOKEN"] = ADMIN_TOKEN
        gateway_env["ROUTER_URLS"] = json.dumps(urls)
        args = ["--factory", "app:create_app", "--app-dir", str(ROOT / "gateway")]
        processes["gateway"] = start_server(
            args, gateway_port, gateway_env, tmp_path / "gateway.log"
        )
        for name, port in (*ports.items(), ("gateway", gateway_port)):
            wait_ready(f"http://127.0.0.1:{port}", processes[name])
        return Stack(f"http://127.0.0.1:{gateway_port}", tmp_path, processes, urls, start)

    yield make
    for process in processes.values():
        process.terminate()
    for process in processes.values():
        process.wait()


def test_isolation_and_streaming(make_stack, mock):
    stack = make_stack()

    # Токены и отделы
    assert stack.client.get("/v1/quota").status_code == 401
    assert stack.ask("coding", {"Authorization": "Bearer wrong"}).status_code == 401
    assert stack.ask("study", {"X-Department": "coding"}).status_code == 403
    assert stack.ask("study", {"X-Role": "coding_primary"}).status_code == 403
    for path in ("/internal/quota", "/internal/reserve"):
        assert stack.client.get(path, headers=stack.headers("coding")).status_code == 404

    # Расход одного отдела не виден другим, заголовки проверки проходят сквозь gateway
    response = stack.ask("coding")
    assert response.headers["x-fact-check"] == "verified"
    assert stack.quota("coding")["used_tokens"] == 200
    assert stack.quota("study")["used_tokens"] == 0
    assert stack.quota("coding")["department"] == "coding"

    # Cooldown тоже свой у каждого отдела
    mock.set({"anthropic": "429"})
    assert stack.ask("coding").json()["model"] == "openai-codex"
    mock.set()
    assert stack.ask("coding").json()["model"] == "openai-codex"
    assert stack.ask("study").json()["model"] == "claude"

    # SSE доходит по кускам, а не одним блоком в конце
    mock.set({"openai": "slow"})
    arrived = []
    body = {"messages": [{"role": "user", "content": "x"}], "stream": True}
    with stack.client.stream(
        "POST", "/v1/chat/completions", json=body, headers=stack.headers("daily")
    ) as response:
        for line in response.iter_lines():
            if line.startswith("data: "):
                arrived.append((time.monotonic(), line[6:]))
    assert arrived[-1][1] == "[DONE]"
    assert arrived[-1][0] - arrived[0][0] > 0.8

    # Клиент ушёл посреди ответа: расход записан, резерв освобождён
    before = stack.quota("daily")["used_tokens"]
    with stack.client.stream(
        "POST", "/v1/chat/completions", json=body, headers=stack.headers("daily")
    ) as response:
        next(line for line in response.iter_lines() if line.startswith("data: "))
    for _ in range(50):
        quota = stack.quota("daily")
        if quota["reserved_tokens"] == 0 and quota["used_tokens"] > before:
            break
        time.sleep(0.1)
    assert quota["reserved_tokens"] == 0
    assert quota["used_tokens"] > before

    # Остановка одного router не задевает остальные
    stack.processes["study"].kill()
    stack.processes["study"].wait()
    assert stack.ask("study").status_code == 502
    assert stack.ask("daily").status_code == 200

    logs = "".join(p.read_text() for p in stack.tmp_path.glob("*.log"))
    assert "SECRET" not in logs
    assert not [t for t in TOKENS.values() if t in logs]


def spend(stack, department, count):
    """Запросы по 10 000 токенов без проверки фактов в резерве."""
    return [stack.ask(department, max_tokens=16).status_code for _ in range(count)]


def test_shares_without_burst(make_stack, mock):
    stack = make_stack(budget=100_000)
    mock.set({"gemini": "400"}, tokens=5000)
    codes = {d: spend(stack, d, 11) for d in DEPARTMENTS}
    used = {d: stack.quota(d)["used_tokens"] for d in DEPARTMENTS}
    assert used == {"coding": 50_000, "study": 35_000, "daily": 15_000}
    assert {d: c.count(200) for d, c in codes.items()} == {"coding": 10, "study": 7, "daily": 3}
    assert all(c[-1] == 429 for c in codes.values())


def test_burst_uses_free_remainder(make_stack, mock):
    stack = make_stack(budget=100_000, burst=True, reserve=50)
    mock.set({"gemini": "400"}, tokens=5000)
    # 100 000 минус неприкосновенные 17 500 (study) и 7 500 (daily)
    assert spend(stack, "coding", 16).count(200) == 15
    assert stack.quota("coding")["used_tokens"] == 75_000
    # Неприкосновенный запас другим отделам остался, общий бюджет не превышен
    assert 200 in spend(stack, "study", 6)
    assert 200 in spend(stack, "daily", 3)
    assert sum(stack.quota(d)["used_tokens"] for d in DEPARTMENTS) <= 100_000


def test_burst_is_atomic_and_safe_when_router_is_down(make_stack, mock):
    stack = make_stack(budget=100_000, burst=True, reserve=0)
    mock.set({"gemini": "400"}, tokens=5000)
    # Все три отдела одновременно делят один остаток: в сумме бюджет не превышен.
    with ThreadPoolExecutor(12) as pool:
        jobs = [pool.submit(stack.ask, d, max_tokens=5000) for d in DEPARTMENTS * 12]
        codes = [job.result().status_code for job in jobs]
    assert set(codes) == {200, 429}
    total = sum(stack.quota(d)["used_tokens"] for d in DEPARTMENTS)
    assert total <= 100_000

    # Расход отдела неизвестен: его доля считается занятой, работа не останавливается.
    stack.processes["daily"].kill()
    stack.processes["daily"].wait()
    assert stack.ask("coding", max_tokens=16).status_code in {200, 429}


def test_coding_api_is_closed_to_other_departments(make_stack):
    stack = make_stack()
    requests = [
        ("GET", "projects", None),
        ("POST", "projects", {"name": "project-a"}),
        ("GET", "diaries", None),
        ("GET", "diaries/task-1", None),
        ("POST", "diaries/task-1/entries", {"section": "done", "author": "x", "text": "x"}),
        ("POST", "tasks", {"project": "project-a", "goal": "x"}),
        ("GET", "tasks/task-1", None),
        ("GET", "unknown", None),
    ]
    for method, path, body in requests:
        url = f"/v1/coding/{path}"
        for department in ("study", "daily"):
            response = stack.client.request(
                method, url, json=body, headers=stack.headers(department)
            )
            assert response.status_code == 403, (department, method, path)
        assert stack.client.request(method, url, json=body).status_code == 401
    assert list((stack.tmp_path / "workspaces").iterdir()) == []

    # Путь не выводит за пределы разрешённых маршрутов даже с токеном coding
    for path in (
        "..%2f..%2finternal%2fquota",
        "%2e%2e/%2e%2e/internal/quota",
        "diaries/..%2fx",
        "tasks/..%2fx",
        "tasks/a.result",
        "tasks/a/b",
    ):
        response = stack.client.get(f"/v1/coding/{path}", headers=stack.headers("coding"))
        assert response.status_code == 404, path


@pytest.mark.parametrize("burst", [False, True])
def test_task_through_gateway(make_stack, mock, burst):
    stack = make_stack(budget=1_000_000, burst=burst)
    headers = stack.headers("coding")

    def post(path, **body):
        return stack.client.post(f"/v1/coding/{path}", json=body, headers=headers)

    assert post("projects", name="project-a").status_code == 201
    mock.set({"anthropic": "429"})
    response = post("tasks", project="project-a", task_id="task-1", goal="Добавить кэш")
    assert response.status_code == 200, response.text
    assert response.json()["provider"] == "openai-codex"
    assert response.headers["x-fact-check"] == "verified"
    diary = stack.client.get("/v1/coding/diaries/task-1", headers=headers)
    assert diary.headers["content-type"].startswith("text/markdown")
    assert "mock-lib 1.2 актуальна" in diary.text
    saved = stack.client.get("/v1/coding/tasks/task-1", headers=headers)
    assert saved.json() == {"task_id": "task-1", "running": False, "result": response.json()}
    quota = stack.quota("coding")
    assert quota["used_tokens"] == 300  # зависимости, исполнитель, проверка ответа
    assert quota["reserved_tokens"] == 0

    mock.set({"anthropic": "429", "openai": "429"})
    response = post("tasks", project="project-a", task_id="task-1")
    assert response.status_code == 503
    assert response.headers["x-task-id"] == "task-1"
    assert int(response.headers["retry-after"]) > 0
    assert stack.quota("coding")["reserved_tokens"] == 0


def test_study_api_is_closed_to_other_departments(make_stack):
    stack = make_stack()
    requests = [
        ("GET", "subjects", None),
        ("GET", "sync", None),
        ("POST", "sync", {}),
        ("GET", "quarantine", None),
        ("POST", "quarantine", {"id": "0" * 12, "action": "discard"}),
        ("POST", "step", {"subject": "maths"}),
        (
            "POST",
            "answer",
            {"subject": "maths", "concept": "x", "step_id": "0" * 12, "answer": "x"},
        ),
        ("POST", "step", {"subject": "maths", "activity": "raid"}),
        ("POST", "hint", {"subject": "maths", "concept": "x", "step_id": "0" * 12}),
        ("POST", "boss", {"subject": "maths"}),
        ("POST", "boss/answer", {"subject": "maths", "boss_id": "0" * 12, "answer": "x"}),
        ("GET", "telemetry", None),
        ("GET", "tree/maths", None),
        ("GET", "languages", None),
        ("GET", "languages/diaries/es/hay", None),
        ("POST", "languages/step", {"language": "es"}),
        ("POST", "languages/hint", {"language": "es", "item": "hay", "step_id": "0" * 12}),
        (
            "POST",
            "languages/answer",
            {"language": "es", "item": "hay", "step_id": "0" * 12, "answer": "x"},
        ),
        ("GET", "diaries/maths/derivation", None),
        ("GET", "portrait", None),
        ("POST", "portrait/target", {"target": "epfl_bachelor"}),
        ("GET", "languages/feed/es/gaps", None),
        ("GET", "unknown", None),
    ]
    for method, path, body in requests:
        url = f"/v1/study/{path}"
        for department in ("coding", "daily"):
            response = stack.client.request(
                method, url, json=body, headers=stack.headers(department)
            )
            assert response.status_code == 403, (department, method, path)
        assert stack.client.request(method, url, json=body).status_code == 401
    assert not (stack.tmp_path / "data").exists()

    headers = stack.headers("study")
    assert stack.client.get("/v1/study/subjects", headers=headers).status_code == 200
    for path in ("..%2f..%2finternal%2fquota", "%2e%2e/%2e%2e/internal/quota", "diaries/..%2fx/y",
        "tree/..%2fx", "languages/diaries/de/x", "languages/diaries/es/..%2f..%2fmaths",
        "languages/step/reserve", "languages/feed/de", "languages/feed/es/..%2fx", "languages/feed/de/querer", "languages/feed/animation/reserve",
        "languages/feed", "portrait/other", "portrait/target/x", "languages/feed/de/gaps"):  # fmt: skip
        assert stack.client.get(f"/v1/study/{path}", headers=headers).status_code == 404, path


@pytest.mark.parametrize("burst", [False, True])
def test_study_step_through_gateway(make_stack, mock, burst):
    stack = make_stack(budget=1_000_000, burst=burst)
    headers = stack.headers("study")
    step = "<explanation>\nCours\n</explanation>\n<question>\nQ\n</question>\n<expected>\nE\n</expected>"
    mock.set(answer=step)
    body = {"subject": "maths"}
    response = stack.client.post("/v1/study/step", json=body, headers=headers)
    assert response.status_code == 200, response.text
    assert response.headers["x-fact-check"] == "verified"
    result = response.json()

    mock.set(answer="<scores>\nmethode: 0.5\n</scores>\n<feedback>\nBien\n</feedback>")
    body |= {"concept": result["concept"], "step_id": result["step_id"], "answer": "x"}
    response = stack.client.post("/v1/study/answer", json=body, headers=headers)
    assert response.json()["dimensions"]["methode"] == 0.5
    quota = stack.quota("study")
    assert (quota["used_tokens"], quota["reserved_tokens"]) == (500, 0)
    diary = stack.client.get(f"/v1/study/diaries/maths/{result['concept']}", headers=headers)
    assert "mock-lib 1.2" in diary.text


@pytest.mark.parametrize("burst", [False, True])
def test_languages_and_boss_through_gateway(make_stack, mock, burst):
    """При burst квоту для каждого нового пути заранее резервирует gateway."""
    stack = make_stack(budget=1_000_000, burst=burst)
    headers = stack.headers("study")

    def post(path, **body):
        response = stack.client.post(f"/v1/study/{path}", json=body, headers=headers)
        assert response.status_code == 200, response.text
        return response.json()

    step = "<explanation>\nCours\n</explanation>\n<question>\nQ\n</question>\n<expected>\nE\n</expected>"
    hint = "\n<hint>\nH\n</hint>"
    mock.set(answer=step + hint)
    turn = post("languages/step", language="es")
    fields = {name: turn[name] for name in ("language", "item", "step_id")}
    assert post("languages/hint", **fields)["hint"] == "H"
    mock.set(answer="<scores>\nusage: 0.5\n</scores>\n<feedback>\nBien\n</feedback>")
    assert post("languages/answer", **fields, answer="x", latency_ms=5)["status"] == "graded"
    shown = stack.client.get("/v1/study/languages", headers=headers).json()
    assert shown["quota"] == {"limit": 140_000, "used": 400}
    diary = f"/v1/study/languages/diaries/es/{turn['item']}"
    assert "lang_es" in stack.client.get(diary, headers=headers).text
    frames = "\n".join(f"build | Quiero {n} | Quiero | хочу {n}" for n in range(3))
    mock.set(answer=f"<title>\nT\n</title>\n<frames>\n{frames}\n</frames>")
    card = post("languages/feed/animation", language="es")["card"]
    feed = stack.client.get("/v1/study/languages/feed/es", headers=headers).json()
    assert [item["id"] for item in feed["items"]] == [card["id"]]
    assert feed["tiktok"] == {"status": "disabled"}
    focused = stack.client.get(f"/v1/study/languages/feed/es/{card['item']}", headers=headers)
    assert focused.json()["items"][0]["skill_id"] == card["skill_id"]
    for other in ("coding", "daily"):  # навыки видит только study
        for path in ("languages", f"languages/feed/es/{card['item']}"):
            denied = stack.client.get(f"/v1/study/{path}", headers=stack.headers(other))
            assert denied.status_code == 403

    used = stack.quota("study")["used_tokens"]
    chosen = post("portrait/target", target="epfl_bachelor")
    shown = stack.client.get("/v1/study/portrait", headers=headers).json()
    assert shown == chosen and shown["universities"]["selected"] == "epfl_bachelor"
    practice = stack.client.get("/v1/study/languages/feed/es/gaps", headers=headers).json()
    assert practice["items"][0]["gap"] == "fragile"
    assert stack.quota("study")["used_tokens"] == used  # портрет моделей не вызывает

    for concept in ("calcul_litteral", "probabilites"):
        mock.set(answer=step)
        turn = post("step", subject="maths", concept=concept)
        mock.set(answer="<scores>\nmethode: 0.5\n</scores>\n<feedback>\nBien\n</feedback>")
        fields = {name: turn[name] for name in ("subject", "concept", "step_id")}
        post("answer", **fields, answer="x")
    mock.set(answer=step)
    boss = post("boss", subject="maths")
    assert boss["status"] == "boss"
    scores = "calcul_litteral: 0.7\nprobabilites: 0.7"
    mock.set(answer=f"<scores>\n{scores}\n</scores>\n<feedback>\nBien\n</feedback>")
    result = post("boss/answer", subject="maths", boss_id=boss["boss_id"], answer="x")
    assert result["defeated"] is True
    assert stack.client.get("/v1/study/tree/maths", headers=headers).json()["fog"] > 0
    assert stack.client.get("/v1/study/telemetry", headers=headers).json()["streak_days"] == 1
    assert stack.quota("study")["reserved_tokens"] == 0
