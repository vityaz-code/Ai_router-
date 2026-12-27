"""Подключения из приложения: ключи провайдеров и школьные входы, без перезапуска.

Права проверяет gateway (ADMIN_TOKEN), сюда ведут только пути /internal/admin/*, закрытые
для токенов отделов. Каждый router хранит секреты в своём STATE_DIR. Школьные разделы есть
только у study.

Наружу секрет не возвращается никогда: в ответах статус и маска. Запись заменяет данные
целиком. Иначе, сменив один адрес, можно было бы отправить старый пароль чужому серверу.
"""

import asyncio
import json
import logging
from collections.abc import Mapping
from datetime import UTC, date, datetime
from typing import Annotated, Any, Literal

from fastapi import APIRouter, HTTPException, Request
from providers import Account, ProviderError, build_accounts
from pydantic import Field, StringConstraints, ValidationError, model_validator
from secret_store import SecretStore
from settings import API_KEY_VARS, Credential, Settings, StrictModel
from state import State
from study_connectors import Connector, Window, load_connectors
from study_sync import Sync, read

log = logging.getLogger("uvicorn.error")

CHECK_TIMEOUT = 30
# Имена аккаунтов из приложения. Отдельные имена позволяют Gemini иметь и ключ, и OAuth.
KEY_ACCOUNT, OAUTH_ACCOUNT = "app", "app-oauth"
STATUSES = {
    "account": "auth_error",
    "rate_limit": "rate_limit",
    "unavailable": "unavailable",
    "rejected": "invalid_response",
}
# От лучшего к худшему: если работает хотя бы один аккаунт, работает и провайдер.
ORDER = ("ok", "unchecked", "rate_limit", "unavailable", "invalid_response", "auth_error")

# Без управляющих символов: перевод строки в пароле - это инъекция в IMAP и HTTP.
Line = Annotated[
    str, StringConstraints(strip_whitespace=True, max_length=2000, pattern=r"^[^\x00-\x1f\x7f]*$")
]
Required = Annotated[Line, StringConstraints(min_length=1)]


class OAuth(StrictModel):
    client_id: Required
    client_secret: Required
    refresh_token: Required
    quota_project_id: Required | None = None
    token_uri: Required | None = None  # как и в .env, нужен для тестов

    def values(self) -> dict[str, str]:
        return self.model_dump(exclude_none=True)


class ProviderInput(StrictModel):
    api_key: (
        Annotated[str, StringConstraints(strip_whitespace=True, pattern=r"^[\x21-\x7e]{8,500}$")]
        | None
    ) = None
    oauth: OAuth | None = None

    @model_validator(mode="after")
    def one_of(self):
        if (self.api_key is None) == (self.oauth is None):
            raise ValueError("send either api_key or oauth")
        return self


class PronoteInput(StrictModel):
    """Логин с паролем либо token: JSON из "python -m pronotepy.create_login"."""

    url: Line = ""
    username: Line = ""
    password: Line = ""
    ent: Line = ""
    token: Annotated[str, StringConstraints(strip_whitespace=True, max_length=4000)] = ""
    account: Literal["student", "parent"] = "student"
    child: Line = ""
    pin: Line = ""

    def variables(self) -> dict[str, str]:
        return {f"PRONOTE_{k.upper()}": v for k, v in self.model_dump().items() if v}


class ClassroomInput(OAuth):
    quota_project_id: None = None

    def variables(self) -> dict[str, str]:
        return {"CLASSROOM_OAUTH": json.dumps(self.values())}


class ImapInput(StrictModel):
    host: Required
    port: int = Field(default=993, ge=1, le=65535)
    user: Required
    password: Required
    senders: Required  # чужие письма читать нельзя, поэтому список обязателен
    folder: Required = "INBOX"

    def variables(self) -> dict[str, str]:
        return {f"IMAP_{k.upper()}": str(v) for k, v in self.model_dump().items()}


# Имя в API -> имя источника в study_connectors, префикс переменных, форма.
SCHOOL = {
    "pronote": ("pronote", "PRONOTE_", PronoteInput),
    "classroom": ("classroom", "CLASSROOM_OAUTH", ClassroomInput),
    "imap": ("mail", "IMAP_", ImapInput),
}


async def parse[T: StrictModel](request: Request, model: type[T]) -> T:
    """Обычный ответ 422 в FastAPI повторяет присланные значения. Здесь это был бы секрет."""
    try:
        return model.model_validate_json(await request.body())
    except ValidationError as exc:
        errors = exc.errors(include_input=False, include_context=False, include_url=False)
        # Имя лишнего поля тоже прислал клиент: по ошибке там может оказаться значение.
        for error in errors:
            if error["type"] == "extra_forbidden":
                error["loc"] = ("unknown field",)
        raise HTTPException(422, errors) from None


def tail(secret: str) -> str:
    return f"…{secret[-4:]}" if len(secret) >= 20 else "…"


def mask_login(login: str) -> str:
    """v.dupont@gmail.com -> v…@gmail.com"""
    name, at, domain = login.partition("@")
    return f"{name[:1]}…{at}{domain}"


def iso(timestamp: float) -> str:
    return datetime.fromtimestamp(timestamp, UTC).isoformat(timespec="seconds")


class Providers:
    """Пул аккаунтов. Аккаунты из приложения идут раньше аккаунтов из .env."""

    def __init__(self, settings: Settings, state: State, store: SecretStore):
        self.settings, self.state, self.store = settings, state, store
        self.accounts: dict[str, list[Account]] = {}
        for api in API_KEY_VARS:
            self._rebuild(api)

    def _rebuild(self, api: str) -> None:
        values = self.store.values(f"provider/{api}") or {}
        added = []
        if key := values.get("api_key"):
            added.append(Credential(KEY_ACCOUNT, api_key=key, source="app"))
        if oauth := values.get("oauth"):
            added.append(Credential(OAUTH_ACCOUNT, oauth=oauth, source="app"))
        # Словарь у dispatcher тот же, список новый: начатые запросы дочитают старый.
        self.accounts |= build_accounts({api: added + self.settings.credentials[api]})

    def save(self, api: str, body: ProviderInput) -> None:
        if body.oauth and api != "gemini":
            raise HTTPException(422, "oauth is supported only for gemini")
        section = f"provider/{api}"
        new = {"oauth": body.oauth.values()} if body.oauth else {"api_key": body.api_key}
        self.store.save(section, (self.store.values(section) or {}) | new)
        self._rebuild(api)

    def _models(self, api: str) -> list[str]:
        """Модели, которые этот отдел вызывает у провайдера."""
        roles = [*self.settings.roles.values(), self.settings.fact_check_role]
        used = (self.settings.providers[name] for role in roles for name in role.chain)
        return sorted({p.model for p in used if p.api == api})

    async def check(self, api: str) -> None:
        async def one(account: Account) -> None:
            status, detail = "ok", None
            for model in self._models(api):
                try:
                    async with asyncio.timeout(CHECK_TIMEOUT):
                        await account.client.check(model)
                except ProviderError as exc:
                    status, detail = STATUSES[exc.kind], f"{model}: {exc}"
                except TimeoutError:
                    status, detail = "unavailable", f"{model}: timed out"
                except Exception as exc:
                    status, detail = "invalid_response", f"{model}: {type(exc).__name__}"
                if status != "ok":
                    break
            if status == "ok":
                self.state.clear_rejection(account.id)
            self.state.set_check(account.id, status, detail)
            log.info("account=%s check: %s", account.label, status)

        await asyncio.gather(*map(one, self.accounts[api]))

    def _account(self, api: str, account: Account) -> dict[str, Any]:
        credential = account.credential
        status, detail, checked_at = self.state.last_check(account.id) or ("unchecked", None, None)
        if reason := self.state.cooldown_reason(account.id):
            status = STATUSES[reason]  # свежий отказ при работе важнее старой проверки
        from_app = credential.source == "app"
        return {
            "name": credential.name,
            "source": credential.source,
            "kind": "oauth" if credential.oauth else "api_key",
            "hint": tail(credential.api_key or credential.oauth["refresh_token"]),
            "status": status,
            "detail": detail,
            "checked_at": checked_at and iso(checked_at),
            "updated_at": self.store.updated_at(f"provider/{api}") if from_app else None,
        }

    def view(self, api: str) -> dict[str, Any]:
        accounts = [self._account(api, a) for a in self.accounts[api]]
        best = min((a["status"] for a in accounts), key=ORDER.index, default="not_configured")
        return {"configured": bool(accounts), "status": best, "accounts": accounts}


class School:
    """Входы в PRONOTE, Classroom и почту. Источник из приложения заменяет тот же из .env."""

    def __init__(
        self, env: Mapping[str, str], settings: Settings, state: State, store: SecretStore
    ):
        self.env, self.state_dir = env, settings.state_dir
        self.state, self.store = state, store
        self.sync: Sync | None = None  # появляется после study_router

    def variables(self, changed: str | None = None, values: dict | None = None) -> dict[str, str]:
        """Окружение, где разделы из приложения заменили свои переменные из .env."""
        result = dict(self.env)
        for source, (_, prefix, _) in SCHOOL.items():
            stored = values if source == changed else self.store.values(f"study/{source}")
            if stored:
                result = {k: v for k, v in result.items() if not k.startswith(prefix)} | stored
        return result

    async def save(self, source: str, values: dict[str, str]) -> None:
        async with self.sync.lock:  # идущий опрос мог бы записать поверх старый токен PRONOTE
            try:
                connectors = load_connectors(self.variables(source, values), self.state_dir)
            except RuntimeError as exc:
                raise HTTPException(422, str(exc)) from None  # в тексте только имена полей
            if SCHOOL[source][0] not in {c.name for c in connectors}:
                raise HTTPException(422, "nothing to save: every field is empty")
            self.store.save(f"study/{source}", values)
            self.sync.replace(connectors)

    def _connector(self, source: str) -> Connector | None:
        return self.sync.connectors.get(SCHOOL[source][0])

    async def check(self, source: str) -> None:
        """Настоящий вход и чтение за сегодня. Задания и карантин не меняются."""
        async with self.sync.lock:
            if (connector := self._connector(source)) is None:
                return
            status, detail, _ = await read(connector, Window(date.today(), date.today()))
            self.state.set_check(f"study/{source}/{connector.fingerprint}", status, detail)
            log.info("study source=%s check: %s", source, status)

    def _hint(self, source: str) -> str:
        values = self.variables()
        if source == "imap":
            return mask_login(values["IMAP_USER"])
        if source == "classroom":
            return tail(json.loads(values["CLASSROOM_OAUTH"])["refresh_token"])
        if token := values.get("PRONOTE_TOKEN", "").strip():
            return mask_login(json.loads(token)["username"])
        return mask_login(values["PRONOTE_USERNAME"])

    def view(self, source: str) -> dict[str, Any]:
        if (connector := self._connector(source)) is None:
            return {"configured": False, "status": "not_configured"}
        check = self.state.last_check(f"study/{source}/{connector.fingerprint}")
        attempts = [a for a in (check, self.sync.attempt(connector)) if a]
        status, detail, at = max(attempts, key=lambda a: a[2], default=("unchecked", None, None))
        updated_at = self.store.updated_at(f"study/{source}")
        return {
            "configured": True,
            "status": status,
            "detail": detail,
            "source": "app" if updated_at else "env",
            "hint": self._hint(source),
            "checked_at": at and iso(at),
            "updated_at": updated_at,
        }


def admin_router(providers: Providers, school: School | None) -> APIRouter:
    router = APIRouter(prefix="/internal/admin")

    @router.get("/connections")
    async def connections():
        result = {"providers": {api: providers.view(api) for api in providers.accounts}}
        if school:
            result["study"] = {source: school.view(source) for source in SCHOOL}
        return result

    def known(name: str, names: Mapping[str, Any]) -> str:
        if name not in names:
            raise HTTPException(404, "not found")
        return name

    @router.post("/providers/{api}")
    async def save_provider(api: str, request: Request):
        known(api, API_KEY_VARS)
        providers.save(api, await parse(request, ProviderInput))
        log.info("%s account replaced from the app", api)
        return providers.view(api)

    @router.post("/providers/{api}/test")
    async def test_provider(api: str):
        await providers.check(known(api, API_KEY_VARS))
        return providers.view(api)

    if school:

        @router.post("/study/{source}")
        async def save_source(source: str, request: Request):
            body = await parse(request, SCHOOL[known(source, SCHOOL)][2])
            await school.save(source, body.variables())
            log.info("study source=%s replaced from the app", source)
            return school.view(source)

        @router.post("/study/{source}/test")
        async def test_source(source: str):
            await school.check(known(source, SCHOOL))
            return school.view(source)

    return router
