"""Адаптеры OpenAI, Anthropic и Gemini с одним интерфейсом: поток Started, Text*, Finished.

Любой сбой превращается в ProviderError без текста провайдера: в нём бывают
фрагменты ключей и запроса. Повторы в SDK выключены, ими управляет dispatch.py.
"""

import asyncio
import hashlib
from collections.abc import AsyncGenerator, Iterator
from contextlib import contextmanager
from dataclasses import dataclass
from typing import Any, Literal, Protocol

import anthropic
import httpx2
import openai
from google import genai
from google.auth.exceptions import GoogleAuthError, TransportError
from google.auth.transport.requests import Request as GoogleRequest
from google.genai import errors as genai_errors
from google.genai import types
from google.oauth2.credentials import Credentials

from settings import Credential

READ_TIMEOUT = 300
CONNECT_TIMEOUT = 10
GOOGLE_TOKEN_URI = "https://oauth2.googleapis.com/token"

ErrorKind = Literal["rate_limit", "account", "unavailable", "rejected"]
FinishReason = Literal["stop", "length", "content_filter"]


class ProviderError(Exception):
    def __init__(self, kind: ErrorKind, detail: str, retry_after: float | None = None):
        super().__init__(f"{kind} ({detail})")
        self.kind = kind
        self.retry_after = retry_after


@dataclass(frozen=True)
class Started:
    """Провайдер принял запрос."""

    provider: str = ""


@dataclass(frozen=True)
class Text:
    text: str


@dataclass(frozen=True)
class Finished:
    reason: FinishReason
    prompt_tokens: int
    completion_tokens: int


Event = Started | Text | Finished


@dataclass(frozen=True)
class Prompt:
    system: str
    messages: list[dict[str, str]]  # только роли user и assistant


@dataclass(frozen=True)
class CallOptions:
    model: str
    max_output_tokens: int
    effort: str | None = None
    google_search: bool = False


class Client(Protocol):
    def stream(self, prompt: Prompt, options: CallOptions) -> AsyncGenerator[Event]: ...

    async def check(self, model: str) -> None:
        """Принимает ли провайдер ключ и открыта ли ему модель. Токены не тратятся."""


def classify(status: int | None, code: str | None, retry_after: float | None) -> ProviderError:
    detail = f"HTTP {status}, {code}"
    if code in {"insufficient_quota", "API_KEY_INVALID"} or status in {401, 402, 403}:
        return ProviderError("account", detail)
    if status == 429:
        return ProviderError("rate_limit", detail, retry_after)
    if status is None or status in {408, 409} or status >= 500:
        return ProviderError("unavailable", detail)
    return ProviderError("rejected", detail)


def _seconds(value: Any) -> float | None:
    try:
        return float(str(value).removesuffix("s"))
    except ValueError:
        return None


class AnthropicClient:
    def __init__(self, credential: Credential):
        self.client = anthropic.AsyncAnthropic(
            api_key=credential.api_key,
            max_retries=0,
            timeout=anthropic.Timeout(READ_TIMEOUT, connect=CONNECT_TIMEOUT),
        )

    @staticmethod
    @contextmanager
    def _errors() -> Iterator[None]:
        try:
            yield
        except anthropic.APIStatusError as exc:
            retry_after = _seconds(exc.response.headers.get("retry-after"))
            # Ошибка внутри уже открытого потока приходит со статусом 200: это сбой провайдера.
            status = exc.status_code if exc.status_code >= 400 else None
            raise classify(status, type(exc).__name__, retry_after) from None
        except anthropic.APIError as exc:
            raise ProviderError("unavailable", type(exc).__name__) from None

    async def check(self, model: str) -> None:
        with self._errors():
            await self.client.models.retrieve(model)

    async def stream(self, prompt: Prompt, options: CallOptions) -> AsyncGenerator[Event]:
        extra = {"output_config": {"effort": options.effort}} if options.effort else {}
        prompt_tokens = completion_tokens = 0
        stop_reason = None
        with self._errors():
            async with await self.client.messages.create(
                model=options.model,
                max_tokens=options.max_output_tokens,
                system=prompt.system,
                messages=prompt.messages,
                stream=True,
                **extra,
            ) as stream:
                async for event in stream:
                    if event.type == "message_start":
                        prompt_tokens = event.message.usage.input_tokens
                        yield Started()
                    elif event.type == "content_block_delta" and event.delta.type == "text_delta":
                        yield Text(event.delta.text)
                    elif event.type == "message_delta":
                        completion_tokens = event.usage.output_tokens
                        stop_reason = event.delta.stop_reason
        if stop_reason is None:
            raise ProviderError("unavailable", "stream ended early")
        reason = {"max_tokens": "length", "refusal": "content_filter"}.get(stop_reason, "stop")
        yield Finished(reason, prompt_tokens, completion_tokens)


class OpenAIClient:
    def __init__(self, credential: Credential):
        self.client = openai.AsyncOpenAI(
            api_key=credential.api_key,
            max_retries=0,
            timeout=openai.Timeout(READ_TIMEOUT, connect=CONNECT_TIMEOUT),
        )

    @staticmethod
    @contextmanager
    def _errors() -> Iterator[None]:
        try:
            yield
        except openai.APIStatusError as exc:
            retry_after = _seconds(exc.response.headers.get("retry-after"))
            raise classify(exc.status_code, exc.code, retry_after) from None
        except openai.APIError as exc:
            raise ProviderError("unavailable", type(exc).__name__) from None

    async def check(self, model: str) -> None:
        with self._errors():
            await self.client.models.retrieve(model)

    async def stream(self, prompt: Prompt, options: CallOptions) -> AsyncGenerator[Event]:
        extra = {"reasoning": {"effort": options.effort}} if options.effort else {}
        final = None
        with self._errors():
            async with await self.client.responses.create(
                model=options.model,
                instructions=prompt.system,
                input=prompt.messages,
                max_output_tokens=options.max_output_tokens,
                store=False,
                stream=True,
                **extra,
            ) as stream:
                async for event in stream:
                    if event.type == "response.created":
                        yield Started()
                    elif event.type in {"response.output_text.delta", "response.refusal.delta"}:
                        yield Text(event.delta)
                    elif event.type in {"response.completed", "response.incomplete"}:
                        final = event.response
                    elif event.type == "response.failed":
                        code = event.response.error.code if event.response.error else None
                        status = 429 if code == "rate_limit_exceeded" else None
                        raise classify(status, code, None)
                    elif event.type == "error":
                        raise classify(None, event.code, None)
        if final is None:
            raise ProviderError("unavailable", "stream ended early")
        reason = "stop"
        if final.incomplete_details:
            filtered = final.incomplete_details.reason == "content_filter"
            reason = "content_filter" if filtered else "length"
        usage = final.usage
        yield Finished(
            reason, usage.input_tokens if usage else 0, usage.output_tokens if usage else 0
        )


class GoogleOAuth(httpx2.Auth):
    """Bearer-токен вместо API-ключа: сам SDK умеет OAuth только для Vertex AI.

    access token обновляется по refresh token и живёт только в памяти.
    """

    def __init__(self, oauth: dict[str, str]):
        self.quota_project = oauth.get("quota_project_id")
        self.credentials = Credentials(
            token=None,
            refresh_token=oauth["refresh_token"],
            client_id=oauth["client_id"],
            client_secret=oauth["client_secret"],
            token_uri=oauth.get("token_uri", GOOGLE_TOKEN_URI),
        )
        self.lock = asyncio.Lock()

    async def async_auth_flow(self, request):
        async with self.lock:
            if not self.credentials.valid:
                await asyncio.to_thread(self.credentials.refresh, GoogleRequest())
        request.headers.pop("x-goog-api-key", None)
        request.headers["Authorization"] = f"Bearer {self.credentials.token}"
        if self.quota_project:
            request.headers["x-goog-user-project"] = self.quota_project
        yield request


class GeminiClient:
    def __init__(self, credential: Credential):
        auth = {"auth": GoogleOAuth(credential.oauth)} if credential.oauth else None
        options = types.HttpOptions(
            timeout=READ_TIMEOUT * 1000,
            retry_options=types.HttpRetryOptions(attempts=1),
            async_client_args=auth,
        )
        # При OAuth ключ не нужен, но SDK требует непустой; хук выше его не отправляет.
        self.client = genai.Client(api_key=credential.api_key or "oauth", http_options=options)

    @staticmethod
    @contextmanager
    def _errors() -> Iterator[None]:
        try:
            yield
        except genai_errors.APIError as exc:
            code, retry_after = GeminiClient._error_info(exc)
            raise classify(exc.code, code, retry_after) from None
        except TransportError as exc:
            raise ProviderError("unavailable", type(exc).__name__) from None
        except GoogleAuthError as exc:
            raise ProviderError("account", type(exc).__name__) from None
        except (genai_errors.UnknownApiResponseError, OSError, httpx2.HTTPError) as exc:
            raise ProviderError("unavailable", type(exc).__name__) from None

    async def check(self, model: str) -> None:
        with self._errors():
            await self.client.aio.models.get(model=model)

    async def stream(self, prompt: Prompt, options: CallOptions) -> AsyncGenerator[Event]:
        search = [types.Tool(google_search=types.GoogleSearch())] if options.google_search else None
        config = types.GenerateContentConfig(
            system_instruction=prompt.system,
            max_output_tokens=options.max_output_tokens,
            tools=search,
        )
        contents = [
            types.Content(
                role="model" if m["role"] == "assistant" else "user",
                parts=[types.Part(text=m["content"])],
            )
            for m in prompt.messages
        ]
        started = False
        finish = usage = None
        blocked = False
        with self._errors():
            async for chunk in await self.client.aio.models.generate_content_stream(
                model=options.model, contents=contents, config=config
            ):
                if not started:
                    started = True
                    yield Started()
                usage = chunk.usage_metadata or usage
                blocked = blocked or bool(
                    chunk.prompt_feedback and chunk.prompt_feedback.block_reason
                )
                for candidate in (chunk.candidates or [])[:1]:
                    finish = candidate.finish_reason or finish
                    for part in (candidate.content and candidate.content.parts) or []:
                        if part.text and not part.thought:
                            yield Text(part.text)
        if finish is None and not blocked:
            raise ProviderError("unavailable", "stream ended early")
        reason = "content_filter"
        if finish == types.FinishReason.STOP:
            reason = "stop"
        elif finish == types.FinishReason.MAX_TOKENS:
            reason = "length"
        prompt_tokens = (usage and usage.prompt_token_count) or 0
        total = (usage and usage.total_token_count) or 0
        # В total входят и рассуждения, и токены поиска.
        yield Finished(reason, prompt_tokens, max(0, total - prompt_tokens))

    @staticmethod
    def _error_info(exc: genai_errors.APIError) -> tuple[str | None, float | None]:
        code, retry_after = exc.status, None
        body = exc.details if isinstance(exc.details, dict) else {}
        error = body.get("error", body)
        for item in (error.get("details") or []) if isinstance(error, dict) else []:
            if item.get("reason") == "API_KEY_INVALID":  # приходит со статусом 400
                code = "API_KEY_INVALID"
            if "retryDelay" in item:
                retry_after = _seconds(item["retryDelay"])
        return code, retry_after


CLIENTS = {"anthropic": AnthropicClient, "openai": OpenAIClient, "gemini": GeminiClient}


@dataclass(frozen=True)
class Account:
    id: str  # api/имя/отпечаток секрета: после замены ключа старый cooldown не действует
    label: str
    client: Client
    credential: Credential


def build_accounts(credentials: dict[str, list[Credential]]) -> dict[str, list[Account]]:
    result = {}
    for api, items in credentials.items():
        result[api] = []
        for item in items:
            secret = item.api_key or repr(sorted(item.oauth.items()))
            fingerprint = hashlib.sha256(secret.encode()).hexdigest()[:12]
            label = f"{api}/{item.name}"
            client = CLIENTS[api](item)
            result[api].append(Account(f"{label}/{fingerprint}", label, client, item))
    return result
