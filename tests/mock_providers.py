"""Мок API OpenAI, Anthropic, Gemini и Google Classroom: те же пути и форматы SSE, что у настоящих.

Поведение задаёт POST /_mock: {"modes": {цель: режим}}, где цель - API или секрет аккаунта.
Режимы: ok, 429, 500, 401, 400, cut (обрыв после части текста), slow (пауза между кусками),
hang (запрос принят, ответа нет), length (ответ упёрся в предел токенов).
"""

import asyncio
import json

from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse, StreamingResponse

app = FastAPI()
modes: dict[str, str] = {}
calls: list[dict] = []
DEFAULTS = {
    "verdict": "VERDICT: OK",  # проверка ответа
    "facts": "FACTS: CHECKED\n- [OK] mock-lib 1.2 актуальна",  # проверка зависимостей
    "answer": None,  # текст исполнителя вместо "<провайдер> answer"
    "tokens": 100,
    "courses": [],  # Classroom
    "work": {},  # id курса -> courseWork
    "submissions": {},
    "materials": {},  # id курса -> courseWorkMaterial (le cours)
    "videos": [],  # TikTok Research API
}
settings = dict(DEFAULTS)


@app.get("/healthz")
async def healthz():
    return {"status": "ok"}


@app.post("/_mock")
async def configure(request: Request):
    body = await request.json()
    modes.clear()
    calls.clear()
    modes.update(body.get("modes", {}))
    settings.update(DEFAULTS)
    settings.update({k: v for k, v in body.items() if k != "modes"})
    return {}


@app.get("/_mock")
async def recorded():
    return calls


def sse(event: str | None, data: dict) -> str:
    return (f"event: {event}\n" if event else "") + f"data: {json.dumps(data)}\n\n"


def begin(api: str, request: Request, body: dict) -> str:
    secret = request.headers.get("x-goog-api-key") or request.headers.get(
        "authorization", ""
    ).removeprefix("Bearer ")
    project = request.headers.get("x-goog-user-project")
    calls.append({"api": api, "secret": secret, "project": project, "body": body})
    return modes.get(secret) or modes.get(api, "ok")


async def failure(api: str, mode: str, secret: str) -> JSONResponse | None:
    if mode == "hang":
        await asyncio.sleep(20)
    if mode not in {"429", "500", "401", "400"}:
        return None
    # Как и настоящие API, повторяет ключ в тексте ошибки: в логи он попасть не должен.
    message = f"mock failure for key {secret}"
    if api == "anthropic":
        kind = {"429": "rate_limit_error", "401": "authentication_error"}.get(mode, "api_error")
        body = {"type": "error", "error": {"type": kind, "message": message}}
    elif api == "openai":
        body = {"error": {"type": "error", "code": f"mock_{mode}", "message": message}}
    else:
        status = {"429": "RESOURCE_EXHAUSTED", "500": "INTERNAL"}.get(mode, "INVALID_ARGUMENT")
        details = [{"@type": "RetryInfo", "retryDelay": "40s"}] if mode == "429" else []
        if mode == "401":  # Gemini сообщает о плохом ключе статусом 400
            details, mode = [{"@type": "ErrorInfo", "reason": "API_KEY_INVALID"}], "400"
        body = {
            "error": {"code": int(mode), "status": status, "message": message, "details": details}
        }
    headers = {"retry-after": "30"} if mode == "429" and api != "gemini" else {}
    return JSONResponse(body, int(mode), headers)


def reply(provider: str) -> list[str]:
    return [settings["answer"]] if settings["answer"] else [f"{provider} ", "answer"]


async def pieces(texts: list[str], mode: str):
    for index, text in enumerate(texts):
        if index and mode == "slow":
            await asyncio.sleep(1)
        yield text
        if mode == "cut":
            return


@app.post("/v1/messages")
async def anthropic(request: Request):
    body = await request.json()
    mode = begin("anthropic", request, body)
    if error := await failure("anthropic", mode, calls[-1]["secret"]):
        return error

    async def events():
        message = {
            "id": "msg_1", "type": "message", "role": "assistant", "model": body["model"],
            "content": [], "stop_reason": None, "stop_sequence": None,
            "usage": {"input_tokens": settings["tokens"] // 2, "output_tokens": 1},
        }  # fmt: skip
        yield sse("message_start", {"type": "message_start", "message": message})
        block = {"type": "text", "text": ""}
        yield sse(
            "content_block_start",
            {"type": "content_block_start", "index": 0, "content_block": block},
        )
        async for text in pieces(reply("claude"), mode):
            delta = {"type": "text_delta", "text": text}
            yield sse(
                "content_block_delta", {"type": "content_block_delta", "index": 0, "delta": delta}
            )
        if mode == "cut":
            error = {"type": "overloaded_error", "message": "mock"}
            yield sse("error", {"type": "error", "error": error})
            return
        yield sse("content_block_stop", {"type": "content_block_stop", "index": 0})
        yield sse(
            "message_delta",
            {
                "type": "message_delta",
                "delta": {"stop_reason": "end_turn", "stop_sequence": None},
                "usage": {"output_tokens": settings["tokens"] - settings["tokens"] // 2},
            },
        )
        yield sse("message_stop", {"type": "message_stop"})

    return StreamingResponse(events(), media_type="text/event-stream")


@app.post("/v1/responses")
async def openai(request: Request):
    body = await request.json()
    mode = begin("openai", request, body)
    if error := await failure("openai", mode, calls[-1]["secret"]):
        return error

    def response(status: str, usage: dict | None = None) -> dict:
        return {
            "id": "resp_1", "object": "response", "created_at": 1, "status": status,
            "model": body["model"], "output": [], "parallel_tool_calls": True,
            "tool_choice": "auto", "tools": [], "error": None, "incomplete_details": None,
            "usage": usage,
        }  # fmt: skip

    async def events():
        yield sse(
            "response.created",
            {"type": "response.created", "sequence_number": 0, "response": response("in_progress")},
        )
        async for text in pieces(reply("openai"), mode):
            yield sse(
                "response.output_text.delta",
                {
                    "type": "response.output_text.delta",
                    "sequence_number": 1,
                    "item_id": "m",
                    "output_index": 0,
                    "content_index": 0,
                    "delta": text,
                    "logprobs": [],
                },  # fmt: skip
            )
        if mode == "cut":
            return
        half = settings["tokens"] // 2
        usage = {
            "input_tokens": half, "output_tokens": settings["tokens"] - half,
            "total_tokens": settings["tokens"], "input_tokens_details": {"cached_tokens": 0},
            "output_tokens_details": {"reasoning_tokens": 0},
        }  # fmt: skip
        yield sse(
            "response.completed",
            {
                "type": "response.completed",
                "sequence_number": 2,
                "response": response("completed", usage),
            },
        )

    return StreamingResponse(events(), media_type="text/event-stream")


@app.post("/v1/models/{call}")
async def gemini(call: str, request: Request):
    body = await request.json()
    mode = begin("gemini", request, body)
    if error := await failure("gemini", mode, calls[-1]["secret"]):
        return error
    system = json.dumps(body.get("systemInstruction", ""))
    texts = ["gemini ", "answer"]
    if "VERDICT" in system:
        texts = [settings["verdict"]]
    elif "FACTS" in system:
        texts = [settings["facts"]]

    async def events():
        async for text in pieces(texts, mode):
            yield sse(
                None, {"candidates": [{"content": {"role": "model", "parts": [{"text": text}]}}]}
            )
        if mode == "cut":
            return
        reason = "MAX_TOKENS" if mode == "length" else "STOP"
        half = settings["tokens"] // 2
        usage = {"promptTokenCount": half, "totalTokenCount": settings["tokens"]}
        yield sse(
            None,
            {
                "candidates": [{"content": {"role": "model", "parts": []}, "finishReason": reason}],
                "usageMetadata": usage,
            },
        )

    return StreamingResponse(events(), media_type="text/event-stream")


@app.get("/v1/models/{model}")
async def model_info(model: str, request: Request):
    """Проверка ключа. Путь у всех трёх API один, различаются заголовки."""
    headers = request.headers
    api = "openai"
    if "anthropic-version" in headers:
        api = "anthropic"
    elif "x-goog-api-key" in headers or headers.get("authorization") == "Bearer mock-access-token":
        api = "gemini"
    mode = begin(api, request, {"model": model})
    if error := await failure(api, mode, calls[-1]["secret"]):
        return error
    if api == "anthropic":
        info = {
            "type": "model",
            "id": model,
            "display_name": model,
            "created_at": "2026-01-01T00:00:00Z",
        }
    elif api == "openai":
        info = {"id": model, "object": "model", "created": 1, "owned_by": "mock"}
    else:
        info = {"name": f"models/{model}"}
    return info


@app.post("/token")
async def google_token(request: Request):
    form = (await request.body()).decode()
    calls.append({"api": "oauth", "secret": "", "body": form})
    return {"access_token": "mock-access-token", "expires_in": 3600, "token_type": "Bearer"}


@app.post("/token-revoked")
async def revoked_token():
    return JSONResponse({"error": "invalid_grant", "error_description": "mock"}, 400)


# --- Google Classroom ---


def classroom(request: Request, name: str, items: list[dict], target: str = "classroom"):
    """По одной записи на страницу, чтобы клиент обязан был листать."""
    mode = modes.get(target, "ok")
    if mode != "ok":
        return JSONResponse({"error": {"code": int(mode), "message": "mock"}}, int(mode))
    if request.headers.get("authorization") != "Bearer mock-access-token":
        return JSONResponse({"error": {"code": 401}}, 401)
    page = int(request.query_params.get("pageToken", 0))
    more = {"nextPageToken": str(page + 1)} if page + 1 < len(items) else {}
    return ({name: items[page : page + 1]} if items else {}) | more


@app.get("/v1/courses")
async def courses(request: Request):
    return classroom(request, "courses", settings["courses"])


@app.get("/v1/courses/{course}/courseWork")
async def course_work(course: str, request: Request):
    return classroom(request, "courseWork", settings["work"].get(course, []))


@app.get("/v1/courses/{course}/courseWorkMaterials")
async def course_materials(course: str, request: Request):
    items = settings["materials"].get(course, [])
    return classroom(request, "courseWorkMaterial", items, "materials")


@app.get("/v1/courses/{course}/courseWork/-/studentSubmissions")
async def submissions(course: str, request: Request):
    return classroom(request, "studentSubmissions", settings["submissions"].get(course, []))


# --- TikTok Research API ---


@app.post("/v2/oauth/token/")
async def tiktok_token(request: Request):
    form = (await request.body()).decode()
    calls.append({"api": "tiktok_token", "secret": "", "body": form})
    if modes.get("tiktok_token"):  # настоящий API сообщает об отказе с кодом 200
        return {"error": "invalid_client", "error_description": f"mock failure for {form}"}
    return {"access_token": "clt.mock", "expires_in": 7200, "token_type": "Bearer"}


@app.post("/v2/research/video/query/")
async def tiktok_videos(request: Request):
    secret = request.headers.get("authorization", "").removeprefix("Bearer ")
    calls.append(
        {
            "api": "tiktok",
            "secret": secret,
            "fields": request.query_params["fields"],
            "cookies": request.cookies,
            "body": await request.json(),
        }
    )
    mode = modes.get("tiktok", "ok")
    if mode == "garbage":
        return {"data": "nope"}
    if mode != "ok":
        error = {"code": f"mock_{mode}", "message": f"mock failure for {secret}", "log_id": "1"}
        return JSONResponse({"data": {}, "error": error}, int(mode))
    data = {"videos": settings["videos"], "cursor": 100, "has_more": False, "search_id": "1"}
    return {"data": data, "error": {"code": "ok", "message": "", "log_id": "1"}}
