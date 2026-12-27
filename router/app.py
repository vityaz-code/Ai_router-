"""Router одного отдела: X-Role -> провайдер по config/routing_tiers.yaml."""

import logging
import os
import time
import uuid
from pathlib import Path
from typing import Annotated, Any, Protocol

import yaml
from fastapi import FastAPI, Header, HTTPException
from pydantic import BaseModel, ConfigDict, Field

DEPARTMENTS = {"coding", "study", "daily"}
CONFIG_DIR = Path(os.environ.get("CONFIG_DIR", "/config"))
DEPARTMENT_DIR = Path(os.environ.get("DEPARTMENT_DIR", "/department"))

log = logging.getLogger("uvicorn.error")


# --- Провайдеры ---------------------------------------------------------------


class ProviderUnavailable(Exception):
    """Провайдер не ответил: router пробует следующий из fallback."""


class ProviderAdapter(Protocol):
    async def complete(self, messages: list[dict[str, Any]]) -> str: ...


class StubAdapter:
    def __init__(self, provider: str, fail: bool):
        self.provider = provider
        self.fail = fail

    async def complete(self, messages: list[dict[str, Any]]) -> str:
        if self.fail:
            raise ProviderUnavailable("simulated by STUB_FAIL_PROVIDERS")
        return f"[stub:{self.provider}] received {len(messages)} message(s)"


def build_adapter(provider: str) -> ProviderAdapter:
    """Точка подключения реальных адаптеров на следующих этапах."""
    mode = os.environ.get("PROVIDER_MODE") or "stub"
    if mode != "stub":
        raise RuntimeError(f"PROVIDER_MODE={mode!r} is not implemented, only 'stub'")
    failing = {p.strip() for p in os.environ.get("STUB_FAIL_PROVIDERS", "").split(",")}
    return StubAdapter(provider, provider in failing)


# --- Конфигурация: ошибка в ней останавливает запуск ---------------------------


class StrictModel(BaseModel):
    model_config = ConfigDict(extra="forbid")


class Role(StrictModel):
    primary: str
    fallback: list[str] = []
    departments: set[str]


class RoutingTiers(StrictModel):
    version: int
    roles: dict[str, Role]


class DepartmentQuota(StrictModel):
    share_percent: int = Field(ge=0, le=100)


class Quotas(StrictModel):
    version: int
    departments: dict[str, DepartmentQuota]


def load_yaml(name: str) -> Any:
    return yaml.safe_load((CONFIG_DIR / name).read_text(encoding="utf-8"))


DEPARTMENT = os.environ["DEPARTMENT"]
if DEPARTMENT not in DEPARTMENTS:
    raise RuntimeError(f"unknown DEPARTMENT: {DEPARTMENT!r}")

tiers = RoutingTiers.model_validate(load_yaml("routing_tiers.yaml"))
for role_name, role in tiers.roles.items():
    if unknown := role.departments - DEPARTMENTS:
        raise RuntimeError(f"routing_tiers.yaml: {role_name}: unknown departments {unknown}")

quotas = Quotas.model_validate(load_yaml("quotas.yaml"))
if set(quotas.departments) != DEPARTMENTS:
    raise RuntimeError("quotas.yaml must list exactly: coding, study, daily")
if sum(q.share_percent for q in quotas.departments.values()) != 100:
    raise RuntimeError("quotas.yaml: share_percent must add up to 100")

ROLES = {name: role for name, role in tiers.roles.items() if DEPARTMENT in role.departments}
ADAPTERS = {p: build_adapter(p) for role in ROLES.values() for p in (role.primary, *role.fallback)}
DISPATCHER_PROMPT = (DEPARTMENT_DIR / "dispatcher_prompt.md").read_text(encoding="utf-8")


# --- API ----------------------------------------------------------------------


class Message(BaseModel):
    model_config = ConfigDict(extra="allow")
    role: str
    content: str | list[dict[str, Any]] | None = None


class ChatRequest(BaseModel):
    # Прочие поля OpenAI-контракта принимаются, но stub их не использует.
    # model игнорируется: провайдера выбирает роль, а не клиент.
    model_config = ConfigDict(extra="allow")
    messages: list[Message] = Field(min_length=1)
    stream: bool = False


app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)


@app.get("/healthz")
async def healthz():
    return {"status": "ok", "service": "router", "department": DEPARTMENT}


@app.post("/v1/chat/completions")
async def chat_completions(
    body: ChatRequest,
    x_department: Annotated[str | None, Header()] = None,
    x_role: Annotated[str | None, Header()] = None,
):
    if x_department != DEPARTMENT:
        raise HTTPException(403, "wrong department")
    if x_role is None:
        raise HTTPException(400, f"X-Role header is required, one of: {sorted(ROLES)}")
    if x_role not in ROLES:
        raise HTTPException(403, f"role is not available here, use one of: {sorted(ROLES)}")
    if body.stream:
        raise HTTPException(400, "stream=true is not supported yet")

    messages = [{"role": "system", "content": DISPATCHER_PROMPT}]
    messages += [m.model_dump(exclude_unset=True) for m in body.messages]

    role = ROLES[x_role]
    for provider in (role.primary, *role.fallback):
        try:
            text = await ADAPTERS[provider].complete(messages)
        except ProviderUnavailable as exc:
            log.warning("role=%s provider=%s unavailable: %s", x_role, provider, exc)
            continue
        log.info("role=%s provider=%s ok", x_role, provider)
        return {
            "id": f"chatcmpl-{uuid.uuid4().hex}",
            "object": "chat.completion",
            "created": int(time.time()),
            "model": provider,
            "choices": [
                {
                    "index": 0,
                    "message": {"role": "assistant", "content": text},
                    "finish_reason": "stop",
                }
            ],
            "usage": {"prompt_tokens": 0, "completion_tokens": 0, "total_tokens": 0},
        }
    raise HTTPException(503, "all providers for this role are unavailable")
