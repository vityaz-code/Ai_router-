"""Gateway: Bearer-токен отдела -> router этого отдела.

Отдел определяется только токеном. Заголовок X-Department необязателен; если он
указывает на чужой отдел, запрос отклоняется с 403.
"""

import hmac
import logging
import os
from contextlib import asynccontextmanager

import httpx
from fastapi import FastAPI, HTTPException, Request, Response

DEPARTMENTS = ("coding", "study", "daily")
MIN_TOKEN_LENGTH = 32
MAX_BODY_BYTES = 1024 * 1024

log = logging.getLogger("uvicorn.error")


def load_tokens() -> dict[str, bytes]:
    tokens = {}
    for department in DEPARTMENTS:
        name = f"GATEWAY_TOKEN_{department.upper()}"
        token = os.environ.get(name, "")
        if len(token) < MIN_TOKEN_LENGTH:
            raise RuntimeError(f"{name} must be at least {MIN_TOKEN_LENGTH} characters")
        tokens[department] = token.encode()
    if len(set(tokens.values())) != len(tokens):
        raise RuntimeError("department tokens must be different")
    return tokens


TOKENS = load_tokens()


@asynccontextmanager
async def lifespan(app: FastAPI):
    # trust_env=False: внутренний трафик не должен уходить в системный прокси.
    async with httpx.AsyncClient(timeout=httpx.Timeout(120, connect=5), trust_env=False) as client:
        app.state.client = client
        yield


app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)


def authenticate(request: Request) -> str:
    scheme, _, token = request.headers.get("authorization", "").partition(" ")
    matched = None
    if scheme.lower() == "bearer":
        candidate = token.strip().encode()
        for department, expected in TOKENS.items():
            if hmac.compare_digest(candidate, expected):
                matched = department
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


@app.get("/healthz")
async def healthz():
    return {"status": "ok", "service": "gateway"}


@app.post("/v1/chat/completions")
async def chat_completions(request: Request):
    department = authenticate(request)
    # Только нужные заголовки: токен клиента за gateway не выходит.
    headers = {"Content-Type": "application/json", "X-Department": department}
    if role := request.headers.get("x-role"):
        headers["X-Role"] = role
    try:
        upstream = await request.app.state.client.post(
            f"http://router-{department}:8000/v1/chat/completions",
            content=await read_body(request),
            headers=headers,
        )
    except httpx.TimeoutException:
        raise HTTPException(504, "department router timed out")
    except httpx.TransportError as exc:
        log.error("router-%s unavailable: %r", department, exc)
        raise HTTPException(502, "department router unavailable")
    return Response(
        upstream.content, upstream.status_code, media_type=upstream.headers.get("content-type")
    )
