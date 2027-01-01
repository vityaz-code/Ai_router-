"""Router одного отдела: OpenAI-совместимый /v1/chat/completions, выбор провайдера по X-Role."""

import asyncio
import json
import logging
import math
import os
import time
import uuid
from collections.abc import AsyncGenerator, Mapping
from contextlib import asynccontextmanager
from dataclasses import dataclass
from typing import Annotated, Any, Literal

import anyio
from admin import Providers, School, admin_router
from coding import coding_router
from dispatch import Answer, ChainFailed, Dispatcher, FactCheck, StreamBroken, collect
from fastapi import Depends, FastAPI, Header, HTTPException, Request
from fastapi.responses import JSONResponse, StreamingResponse
from language_feed import feed_router, load_feed_config
from languages import LanguageTutor, language_router
from portrait import Portrait, portrait_router
from providers import Prompt, Started, Text
from pydantic import BaseModel, ConfigDict, Field
from secret_store import SecretStore
from settings import FACT_CHECK, load_settings
from state import Reservation, State, today
from study import study_router
from study_adaptive import Graphs, Mastery, Tutor
from study_connectors import load_connectors
from study_readiness import Readiness
from study_subjects import Subjects
from study_sync import Sync
from telemetry import Log
from universities import FolderCatalog
from video_search import load_search

KEEPALIVE_SECONDS = 15
UNSUPPORTED = ("tools", "tool_choice", "functions", "function_call", "response_format", "audio")

log = logging.getLogger("uvicorn.error")


class TextPart(BaseModel):
    type: Literal["text"]
    text: str


class Message(BaseModel):
    role: Literal["system", "developer", "user", "assistant"]
    content: str | list[TextPart]

    @property
    def text(self) -> str:
        if isinstance(self.content, str):
            return self.content
        return "".join(part.text for part in self.content)


class StreamOptions(BaseModel):
    include_usage: bool = False


class ChatRequest(BaseModel):
    # model и параметры сэмплинга (temperature и т.п.) принимаются, но не используются:
    # модель выбирает роль, а новые модели сэмплинг не поддерживают.
    model_config = ConfigDict(extra="allow")
    messages: list[Message] = Field(min_length=1)
    stream: bool = False
    stream_options: StreamOptions | None = None
    max_tokens: int | None = Field(default=None, ge=16)
    max_completion_tokens: int | None = Field(default=None, ge=16)
    n: Literal[1] | None = None


@dataclass
class Call:
    role: str
    prompt: Prompt
    max_tokens: int
    check: bool
    stream: bool
    include_usage: bool


class EventStream(StreamingResponse):
    """SSE, который закрывает генератор и при отключении клиента: иначе завис бы резерв квоты."""

    def __init__(self, content: AsyncGenerator[str], headers: dict[str, str]):
        super().__init__(
            content,
            media_type="text/event-stream",
            headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no", **headers},
        )

    async def __call__(self, scope, receive, send) -> None:
        try:
            await super().__call__(scope, receive, send)
        finally:
            with anyio.CancelScope(shield=True):
                await self.body_iterator.aclose()


async def with_keepalive(source: AsyncGenerator[Any], seconds: float) -> AsyncGenerator[Any]:
    """Повторяет source и выдаёт None, если событий нет дольше seconds."""
    end = object()

    async def advance() -> Any:
        return await anext(source, end)

    task = None
    try:
        while True:
            task = task or asyncio.create_task(advance())
            done, _ = await asyncio.wait({task}, timeout=seconds)
            if not done:
                yield None
                continue
            event, task = task.result(), None
            if event is end:
                return
            yield event
    finally:
        with anyio.CancelScope(shield=True):
            if task:
                task.cancel()
                await asyncio.gather(task, return_exceptions=True)
            await source.aclose()


def fact_check_field(result: FactCheck) -> dict[str, Any]:
    return {
        "status": result.status,
        "provider": "gemini",
        "reason": result.reason,
        "notes": result.notes,
    }


def usage_field(answer: Answer) -> dict[str, int]:
    return {
        "prompt_tokens": answer.prompt_tokens,
        "completion_tokens": answer.completion_tokens,
        "total_tokens": answer.prompt_tokens + answer.completion_tokens,
    }


def chain_error(exc: ChainFailed) -> HTTPException:
    if exc.rejected:
        return HTTPException(400, "every provider for this role rejected the request")
    headers = {"Retry-After": str(math.ceil(exc.retry_after))} if exc.retry_after else None
    return HTTPException(503, "all providers for this role are unavailable", headers)


async def sse(call: Call, provider: str, events: AsyncGenerator[Any]) -> AsyncGenerator[str]:
    """events - уже с keepalive: None означает, что событий пока нет."""
    completion_id, created = f"chatcmpl-{uuid.uuid4().hex}", int(time.time())
    opened = False

    def chunk(delta: dict[str, str], finish: str | None = None, **extra: Any) -> str:
        body = {
            "id": completion_id,
            "object": "chat.completion.chunk",
            "created": created,
            "model": provider,
            "choices": [{"index": 0, "delta": delta, "finish_reason": finish}],
            **extra,
        }
        return f"data: {json.dumps(body, ensure_ascii=False)}\n\n"

    def error(message: str) -> str:
        body = {"error": {"message": message, "type": "upstream_error", "code": "provider_failed"}}
        return f"data: {json.dumps(body)}\n\n"

    try:
        yield ": started\n\n"
        async for event in events:
            if event is None:
                yield ": keepalive\n\n"
            elif isinstance(event, Started):
                provider = event.provider  # fallback до первого текста клиенту не виден
            elif isinstance(event, Text):
                role = {} if opened else {"role": "assistant"}
                opened = True
                yield chunk({**role, "content": event.text})
            elif isinstance(event, Answer):
                yield chunk(
                    {} if opened else {"role": "assistant", "content": ""},
                    event.finish_reason,
                    fact_check=fact_check_field(event.fact_check),
                )
                if call.include_usage:
                    yield chunk({}, choices=[], usage=usage_field(event))
    except StreamBroken:
        yield error("provider failed in the middle of the answer, the text above is incomplete")
    except ChainFailed as exc:
        yield error(chain_error(exc).detail)
    except Exception as exc:
        log.error("stream failed: %s", type(exc).__name__)
        yield error("internal router error")
    finally:
        with anyio.CancelScope(shield=True):
            await events.aclose()
    yield "data: [DONE]\n\n"


def create_app(env: Mapping[str, str] = os.environ) -> FastAPI:
    settings = load_settings(env)
    state = State(settings.state_dir)
    store = SecretStore(settings.state_dir)
    providers = Providers(settings, state, store)
    accounts = providers.accounts
    dispatcher = Dispatcher(settings, state, accounts)
    burst = settings.quotas.burst.enabled
    for api, items in accounts.items():
        log.info("%s accounts: %s", api, [a.label for a in items] or "none")

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        yield
        state.close()

    app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)
    app.state.router_state = state
    if settings.department == "coding":
        app.include_router(coding_router(settings, dispatcher, state))
    school = None
    if settings.department == "study":
        school = School(env, settings, state, store)
        connectors = load_connectors(school.variables(), settings.state_dir)
        log.info("study sources: %s", [c.name for c in connectors] or "none")
        subjects = Subjects(settings.config_dir / "study_subjects.yaml", settings.data_dir)
        graphs = Graphs(settings.department_dir / "skills", subjects)
        school.sync = Sync(subjects, graphs, Mastery(subjects), connectors)
        timezone = subjects.catalog.student.timezone
        journal = settings.data_dir / "telemetry"
        teacher = Tutor(
            settings,
            dispatcher,
            state,
            subjects,
            graphs,
            school.sync.mastery,
            Log(journal / "school.json", timezone),
            school.sync.cours,
        )
        readiness = Readiness(teacher, school.sync)
        app.include_router(study_router(teacher, school.sync, readiness))
        # Языкам не передаётся ничего школьного: ни предметы, ни граф, ни источники.
        journal = Log(journal / "languages.json", timezone)
        tutor = LanguageTutor(settings, dispatcher, state, journal)
        app.include_router(language_router(tutor))
        feed = load_feed_config(settings.config_dir / "study_feed.yaml")
        search = load_search(env, feed.tiktok.provider)
        log.info("video search: %s", search.name if search else "off")
        app.include_router(feed_router(tutor, feed, search))
        levels = {code: language.cefr for code, language in feed.languages.items()}
        catalog = FolderCatalog(settings.department_dir / "universities")
        app.include_router(portrait_router(Portrait(readiness, tutor, levels, catalog)))
    app.include_router(admin_router(providers, school))

    def parse_call(
        body: ChatRequest,
        x_department: Annotated[str | None, Header()] = None,
        x_role: Annotated[str | None, Header()] = None,
        x_fact_check: Annotated[str | None, Header()] = None,
    ) -> Call:
        if x_department != settings.department:
            raise HTTPException(403, "wrong department")
        if x_role is None:
            raise HTTPException(400, f"X-Role header is required, one of: {sorted(settings.roles)}")
        if x_role not in settings.roles:
            raise HTTPException(
                403, f"role is not available here, use one of: {sorted(settings.roles)}"
            )
        if used := [name for name in UNSUPPORTED if (body.model_extra or {}).get(name)]:
            raise HTTPException(400, f"not supported by this router: {used}")
        if body.messages[-1].role != "user":
            raise HTTPException(400, "the last message must have role 'user'")

        role = settings.roles[x_role]
        system = [settings.dispatcher_prompt]
        system += [m.text for m in body.messages if m.role in {"system", "developer"}]
        dialog = [
            {"role": m.role, "content": m.text}
            for m in body.messages
            if m.role in {"user", "assistant"}
        ]
        if any(not m["content"].strip() for m in dialog):
            raise HTTPException(400, "messages must not be empty")
        limits = (body.max_tokens, body.max_completion_tokens, role.max_output_tokens)
        return Call(
            role=x_role,
            prompt=Prompt("\n\n".join(system), dialog),
            max_tokens=min(limit for limit in limits if limit is not None),
            check=x_role != FACT_CHECK
            and (role.fact_check == "required" or (x_fact_check or "").lower() == "true"),
            stream=body.stream,
            include_usage=bool(body.stream_options and body.stream_options.include_usage),
        )

    def reserve(call: Call, ceiling: int) -> Reservation:
        return dispatcher.reserve(call.role, call.prompt, call.max_tokens, call.check, ceiling)

    @app.get("/healthz")
    async def healthz():
        return {"status": "ok", "service": "router", "department": settings.department}

    @app.get("/internal/quota")
    async def quota():
        return {
            "department": settings.department,
            "day": today(),
            "share_percent": settings.quotas.departments[settings.department].share_percent,
            "share_tokens": settings.share_limit,
            "used_tokens": state.used(),
            "reserved_tokens": state.reserved(),
            "used_by_provider": state.used_by_provider(),
            "burst_enabled": burst,
        }

    @app.post("/internal/reserve")
    async def reserve_for_burst(
        call: Annotated[Call, Depends(parse_call)],
        x_quota_ceiling: Annotated[int, Header()],
    ):
        """Только для gateway: потолок с учётом свободного остатка других отделов."""
        return {"reservation": state.park(reserve(call, x_quota_ceiling))}

    @app.post("/v1/chat/completions")
    async def chat_completions(
        request: Request,
        call: Annotated[Call, Depends(parse_call)],
        x_reservation: Annotated[str | None, Header()] = None,
    ):
        if burst:
            reservation = state.claim(x_reservation or "")
            if reservation is None:
                raise HTTPException(503, "quota reservation is missing or expired, retry")
        else:
            reservation = reserve(call, settings.share_limit)
        if not reservation.allowed and call.role != FACT_CHECK:
            state.release(reservation)
            raise HTTPException(429, "department token quota is exhausted for today (UTC)")

        events = dispatcher.answer(
            call.role, call.prompt, call.max_tokens, call.check, reservation, not call.stream
        )
        try:
            if call.stream:
                # Статус ответа определяется здесь: пока провайдер не принял запрос, клиент ещё
                # может получить обычную ошибку вместо оборванного потока. Но не дольше
                # KEEPALIVE_SECONDS: без единого байта телефон сочтёт gateway зависшим.
                events = with_keepalive(events, KEEPALIVE_SECONDS)
                first = await anext(events)
                provider = first.provider if first else settings.roles[call.role].primary
                expected = call.check or call.role == FACT_CHECK
                header = {"X-Fact-Check": "in-stream" if expected else "skipped"}
                return EventStream(sse(call, provider, events), header)
            provider, text, answer = await collect(events)
        except ChainFailed as exc:
            raise chain_error(exc) from None

        return JSONResponse(
            {
                "id": f"chatcmpl-{uuid.uuid4().hex}",
                "object": "chat.completion",
                "created": int(time.time()),
                "model": provider,
                "choices": [
                    {
                        "index": 0,
                        "message": {"role": "assistant", "content": text},
                        "finish_reason": answer.finish_reason,
                    }
                ],
                "usage": usage_field(answer),
                "fact_check": fact_check_field(answer.fact_check),
            },
            headers={"X-Fact-Check": answer.fact_check.status},
        )

    return app
