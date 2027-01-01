"""Gateway: Bearer-токен отдела -> router этого отдела.

Отдел определяется только токеном. Заголовок X-Department необязателен; если он
указывает на чужой отдел, запрос отклоняется с 403.

При включённом burst gateway ещё и согласует квоту: router каждого отдела видит
только свой расход, поэтому свободный остаток считается здесь. Между отделами
передаются только числа.

/v1/admin/* открывает отдельный ADMIN_TOKEN. Токены отделов там получают 403, а сам
ADMIN_TOKEN не даёт доступа к отделам и в router не передаётся.
"""

import asyncio
import hmac
import json
import logging
import os
import re
from collections.abc import AsyncGenerator, Mapping
from contextlib import asynccontextmanager
from dataclasses import dataclass
from pathlib import Path

import anyio
import httpx
import yaml
from fastapi import FastAPI, HTTPException, Request, Response
from fastapi.responses import StreamingResponse

DEPARTMENTS = ("coding", "study", "daily")
MIN_TOKEN_LENGTH = 32
MAX_BODY_BYTES = 1024 * 1024
FORWARDED_REQUEST_HEADERS = ("x-role", "x-fact-check")
FORWARDED_RESPONSE_HEADERS = (
    "x-fact-check",
    "x-task-id",
    "retry-after",
    "cache-control",
    "x-accel-buffering",
)


@dataclass(frozen=True)
class DepartmentApi:
    """Отдельное API одного отдела: /v1/<отдел>/*, только с его токеном."""

    # Явный список: путь клиента не должен привести к /internal/* или чужому маршруту.
    paths: re.Pattern
    # POST-маршруты, которые тратят квоту, и где для них резервировать её при burst.
    metered: dict[str, str]
    timeouts: dict[str, int]  # секунды, для долгих POST


NAME = r"[A-Za-z0-9][A-Za-z0-9_-]{0,63}"
STUDY_METERED = (
    "step", "answer", "boss", "boss/answer", "languages/step", "languages/answer",
    "languages/feed/animation",
)  # fmt: skip
APIS = {
    "coding": DepartmentApi(
        re.compile(rf"projects|tasks|tasks/{NAME}|diaries|diaries/{NAME}(/entries)?"),
        {"tasks": "/internal/coding/reserve"},
        {"tasks": 1800},  # до трёх последовательных вызовов моделей
    ),
    "study": DepartmentApi(
        re.compile(
            rf"subjects|sync|quarantine|cours|readiness|grades|step|hint|answer|boss|boss/answer|telemetry|portrait|portrait/target|tree/{NAME}"
            rf"|diaries/{NAME}/{NAME}"
            rf"|languages|languages/(step|hint|answer)|languages/diaries/(es|fr|en)/{NAME}"
            rf"|languages/feed/(es|fr|en|animation)|languages/feed/(es|fr|en)/{NAME}"
        ),
        {path: f"/internal/study/{path}/reserve" for path in STUDY_METERED},
        dict.fromkeys(STUDY_METERED, 1800) | {"sync": 300},
    ),
}

# Управление подключениями: /v1/admin/*, только с ADMIN_TOKEN.
ADMIN_PATHS = re.compile(
    r"connections|providers/(anthropic|openai|gemini)(/test)?|study/(pronote|classroom|imap)(/test)?"
)
ADMIN_TIMEOUTS = {"providers": 100, "study": 300}  # школьный вход ждёт и конца идущего опроса
UNREACHABLE = {"configured": None, "status": "router_unavailable"}
# От лучшего к худшему: провайдер исправен, если он исправен во всех отделах.
ADMIN_STATUSES = (
    "ok", "unchecked", "rate_limit", "unavailable", "invalid_response", "auth_error",
    "not_configured", "router_unavailable",
)  # fmt: skip

log = logging.getLogger("uvicorn.error")


def load_tokens(env: Mapping[str, str]) -> dict[str, bytes]:
    tokens = {}
    for department in DEPARTMENTS:
        name = f"GATEWAY_TOKEN_{department.upper()}"
        token = env.get(name, "")
        if len(token) < MIN_TOKEN_LENGTH:
            raise RuntimeError(f"{name} must be at least {MIN_TOKEN_LENGTH} characters")
        tokens[department] = token.encode()
    if len(set(tokens.values())) != len(tokens):
        raise RuntimeError("department tokens must be different")
    return tokens


def load_admin_token(env: Mapping[str, str], tokens: dict[str, bytes]) -> bytes | None:
    """Без ADMIN_TOKEN управление подключениями выключено, всё остальное работает."""
    token = env.get("ADMIN_TOKEN", "").encode()
    if not token:
        return None
    if len(token) < MIN_TOKEN_LENGTH:
        raise RuntimeError(f"ADMIN_TOKEN must be at least {MIN_TOKEN_LENGTH} characters")
    if token in tokens.values():
        raise RuntimeError("ADMIN_TOKEN must differ from department tokens")
    return token


class BurstQuota:
    """Потолок отдела = бюджет минус то, что занято или неприкосновенно у остальных."""

    def __init__(self, config: dict):
        self.enabled = config["burst"]["enabled"]
        self.total = config["daily_token_budget"]
        self.shares = {
            d: self.total * config["departments"][d]["share_percent"] // 100 for d in DEPARTMENTS
        }
        self.reserve_percent = config["burst"]["reserve_percent"]
        # Без блокировки два отдела могли бы одновременно занять один и тот же остаток.
        self.lock = asyncio.Lock()

    def ceiling(self, department: str, committed: dict[str, int]) -> int:
        others = (
            max(committed[d], self.shares[d] * self.reserve_percent // 100)
            for d in DEPARTMENTS
            if d != department
        )
        return self.total - sum(others)


class ProxyStream(StreamingResponse):
    """Закрывает соединение с router и при отключении клиента."""

    async def __call__(self, scope, receive, send) -> None:
        try:
            await super().__call__(scope, receive, send)
        finally:
            with anyio.CancelScope(shield=True):
                await self.body_iterator.aclose()


def match_token(request: Request, tokens: dict[str, bytes]) -> str | None:
    scheme, _, token = request.headers.get("authorization", "").partition(" ")
    matched = None
    if scheme.lower() == "bearer":
        candidate = token.strip().encode()
        for name, expected in tokens.items():
            if hmac.compare_digest(candidate, expected):
                matched = name
    return matched


def authenticate_admin(request: Request, tokens: dict[str, bytes], admin: bytes | None) -> None:
    if department := match_token(request, tokens):
        log.warning("admin access denied: token=%s", department)
        raise HTTPException(403, "department tokens cannot manage connections")
    if admin is None:
        raise HTTPException(403, "connection management is off: set ADMIN_TOKEN in .env")
    if match_token(request, {"admin": admin}) is None:
        raise HTTPException(401, "invalid admin token", {"WWW-Authenticate": "Bearer"})


def authenticate(request: Request, tokens: dict[str, bytes]) -> str:
    matched = match_token(request, tokens)
    if matched is None:
        raise HTTPException(401, "invalid department token", {"WWW-Authenticate": "Bearer"})
    requested = request.headers.get("x-department")
    if requested is not None and requested != matched:
        log.warning("cross-department access denied: token=%s requested=%r", matched, requested)
        raise HTTPException(403, "token does not belong to the requested department")
    return matched


async def read_body(request: Request) -> bytes:
    body = bytearray()
    async for chunk in request.stream():
        body += chunk
        if len(body) > MAX_BODY_BYTES:
            raise HTTPException(413, "request body too large")
    return bytes(body)


async def relay(upstream: httpx.Response) -> AsyncGenerator[bytes]:
    try:
        async for chunk in upstream.aiter_raw():
            yield chunk
    except httpx.TransportError as exc:
        log.error("router stream broken: %r", exc)
        error = {
            "error": {"message": "department router connection lost", "type": "upstream_error"}
        }
        yield f"data: {json.dumps(error)}\n\ndata: [DONE]\n\n".encode()
    finally:
        with anyio.CancelScope(shield=True):
            await upstream.aclose()


def response_headers(upstream: httpx.Response) -> dict[str, str]:
    return {k: v for k in FORWARDED_RESPONSE_HEADERS if (v := upstream.headers.get(k))}


def merge_departments(parts: dict[str, dict]) -> dict:
    """Один провайдер глазами трёх router."""
    return {
        "configured": any(p["configured"] for p in parts.values()),
        "status": max((p["status"] for p in parts.values()), key=ADMIN_STATUSES.index),
        "departments": parts,
    }


def create_app(env: Mapping[str, str] = os.environ) -> FastAPI:
    tokens = load_tokens(env)
    admin_token = load_admin_token(env, tokens)
    routers = {d: f"http://router-{d}:8000" for d in DEPARTMENTS}
    routers.update(json.loads(env.get("ROUTER_URLS", "{}")))  # переопределяется только в тестах
    config = Path(env.get("CONFIG_DIR", "/config")) / "quotas.yaml"
    burst = BurstQuota(yaml.safe_load(config.read_text(encoding="utf-8")))

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        # trust_env=False: внутренний трафик не должен уходить в системный прокси.
        timeout = httpx.Timeout(600, connect=5)
        async with httpx.AsyncClient(timeout=timeout, trust_env=False) as client:
            app.state.client = client
            yield

    app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)

    def url(department: str, path: str) -> str:
        return routers[department] + path

    async def send(method: str, department: str, path: str, **kwargs) -> httpx.Response:
        client = app.state.client
        stream = kwargs.pop("stream", False)
        request = client.build_request(method, url(department, path), **kwargs)
        try:
            return await client.send(request, stream=stream)
        except httpx.TimeoutException:
            raise HTTPException(504, "department router timed out")
        except httpx.TransportError as exc:
            log.error("router-%s unavailable: %r", department, exc)
            raise HTTPException(502, "department router unavailable")

    async def committed_tokens(department: str) -> int:
        try:
            response = await send("GET", department, "/internal/quota", timeout=5)
            response.raise_for_status()
            quota = response.json()
            return quota["used_tokens"] + quota["reserved_tokens"]
        except (HTTPException, httpx.HTTPStatusError):
            # Расход неизвестен: считаем долю отдела занятой целиком.
            return burst.shares[department]

    async def reserve(
        department: str, body: bytes, headers: dict[str, str], path: str = "/internal/reserve"
    ) -> httpx.Response:
        async with burst.lock:
            others = [d for d in DEPARTMENTS if d != department]
            committed = dict(zip(others, await asyncio.gather(*map(committed_tokens, others))))
            ceiling = str(burst.ceiling(department, committed))
            return await send(
                "POST",
                department,
                path,
                content=body,
                headers={**headers, "X-Quota-Ceiling": ceiling},
                timeout=5,
            )

    @app.get("/healthz")
    async def healthz():
        return {"status": "ok", "service": "gateway"}

    @app.get("/v1/quota")
    async def quota(request: Request):
        """Расход и доля своего отдела."""
        upstream = await send("GET", authenticate(request, tokens), "/internal/quota", timeout=5)
        return Response(upstream.content, upstream.status_code, media_type="application/json")

    @app.post("/v1/chat/completions")
    async def chat_completions(request: Request):
        department = authenticate(request, tokens)
        body = await read_body(request)
        # Только нужные заголовки: токен клиента за gateway не выходит.
        headers = {"Content-Type": "application/json", "X-Department": department}
        for name in FORWARDED_REQUEST_HEADERS:
            if value := request.headers.get(name):
                headers[name] = value
        if burst.enabled:
            reserved = await reserve(department, body, headers)
            if reserved.status_code != 200:
                return Response(
                    reserved.content, reserved.status_code, media_type="application/json"
                )
            headers["X-Reservation"] = reserved.json()["reservation"]

        upstream = await send(
            "POST", department, "/v1/chat/completions", content=body, headers=headers, stream=True
        )
        content_type = upstream.headers.get("content-type", "application/json")
        if content_type.startswith("text/event-stream"):
            return ProxyStream(
                relay(upstream), upstream.status_code, response_headers(upstream), content_type
            )
        try:
            content = await upstream.aread()
        except httpx.TransportError as exc:
            log.error("router-%s connection lost: %r", department, exc)
            raise HTTPException(502, "department router connection lost")
        finally:
            await upstream.aclose()
        return Response(
            content, upstream.status_code, response_headers(upstream), media_type=content_type
        )

    async def department_api(owner: str, path: str, request: Request) -> Response:
        department = authenticate(request, tokens)
        if department != owner:
            raise HTTPException(403, f"this API is only available to the {owner} department")
        api = APIS[owner]
        if not api.paths.fullmatch(path):
            raise HTTPException(404, "not found")
        body = await read_body(request)
        headers = {"Content-Type": "application/json", "X-Department": department}
        timeout = httpx.Timeout(30, connect=5)
        if request.method == "POST":
            timeout = httpx.Timeout(api.timeouts.get(path, 30), connect=5)
            if burst.enabled and path in api.metered:
                reserved = await reserve(department, body, headers, api.metered[path])
                if reserved.status_code != 200:
                    return Response(
                        reserved.content, reserved.status_code, media_type="application/json"
                    )
                headers["X-Reservation"] = reserved.json()["reservation"]
        upstream = await send(
            request.method,
            department,
            f"/v1/{owner}/{path}",
            content=body,
            headers=headers,
            timeout=timeout,
        )
        return Response(
            upstream.content,
            upstream.status_code,
            response_headers(upstream),
            media_type=upstream.headers.get("content-type"),
        )

    @app.api_route("/v1/coding/{path:path}", methods=["GET", "POST"])
    async def coding(path: str, request: Request):
        """Проекты, дневники и задачи."""
        return await department_api("coding", path, request)

    @app.api_route("/v1/study/{path:path}", methods=["GET", "POST"])
    async def study(path: str, request: Request):
        """Предметы, синхронизация со школой, карантин и обучение."""
        return await department_api("study", path, request)

    # --- подключения ---

    async def ask_all(method: str, path: str, body: bytes, timeout: int) -> dict:
        """Ответы трёх router. Недоступный - None, а не ошибка: остальные видны и без него."""

        async def ask(department: str) -> httpx.Response | None:
            try:
                return await send(
                    method,
                    department,
                    f"/internal/admin/{path}",
                    content=body,
                    timeout=httpx.Timeout(timeout, connect=5),
                )
            except HTTPException:
                return None

        return dict(zip(DEPARTMENTS, await asyncio.gather(*map(ask, DEPARTMENTS))))

    async def all_connections() -> dict:
        answers = await ask_all("GET", "connections", b"", 10)
        views = {d: r.json() if r and r.status_code == 200 else None for d, r in answers.items()}
        providers = {
            api: merge_departments(
                {
                    d: view["providers"][api] if view else UNREACHABLE | {"accounts": []}
                    for d, view in views.items()
                }
            )
            for api in ("anthropic", "openai", "gemini")
        }
        study = views["study"]
        sources = ("pronote", "classroom", "imap")
        return {
            "providers": providers,
            "study": study["study"] if study else dict.fromkeys(sources, UNREACHABLE),
        }

    async def for_every_department(path: str, body: bytes) -> dict | Response:
        """Ключ провайдера нужен всем отделам, но каждый router хранит свою копию."""
        answers = await ask_all("POST", path, body, ADMIN_TIMEOUTS["providers"])
        for answer in answers.values():
            if answer is not None and 400 <= answer.status_code < 500:  # проверка у всех одна
                return Response(answer.content, answer.status_code, media_type="application/json")
        failed = [d for d, r in answers.items() if r is None or r.status_code != 200]
        if failed:
            raise HTTPException(502, f"not done for: {', '.join(failed)}. Repeat the request")
        return merge_departments({d: r.json() for d, r in answers.items()})

    @app.api_route("/v1/admin/{path:path}", methods=["GET", "POST"])
    async def admin(path: str, request: Request):
        """Статус подключений, запись и проверка. Секреты принимаются, но не отдаются."""
        authenticate_admin(request, tokens, admin_token)
        if not ADMIN_PATHS.fullmatch(path):
            raise HTTPException(404, "not found")
        if (path == "connections") != (request.method == "GET"):
            raise HTTPException(405, "method not allowed")
        if path == "connections":
            return await all_connections()
        body = await read_body(request)
        section = path.partition("/")[0]
        if section == "providers":
            return await for_every_department(path, body)
        # Школьные данные уходят только в router-study.
        upstream = await send(
            "POST",
            "study",
            f"/internal/admin/{path}",
            content=body,
            timeout=httpx.Timeout(ADMIN_TIMEOUTS[section], connect=5),
        )
        return Response(upstream.content, upstream.status_code, media_type="application/json")

    return app
