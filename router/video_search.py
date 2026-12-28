"""Поиск учебных видео: интерфейс и официальный TikTok Research API.

Работает только на сервере и только с ключом приложения: ни входа пользователя, ни cookies, ни
разбора страниц. Новый источник - класс с name и search(), добавленный в load_search.
"""

import re
from collections.abc import Mapping
from dataclasses import dataclass
from datetime import datetime, timedelta
from typing import Protocol

import httpx2
import telemetry

TIKTOK_URL = "https://open.tiktokapis.com"
TIMEOUT = 8  # два запроса подряд должны уложиться в 30 с, которые ждёт gateway
LOOKBACK_DAYS = 29  # между start_date и end_date допускается не больше 30 дней
MAX_CAPTION = 300
USERNAME = re.compile(r"[A-Za-z0-9_.]{1,64}")
VIDEO_ID = re.compile(r"[0-9]{1,24}")


@dataclass(frozen=True)
class VideoQuery:
    language: str
    level: str  # CEFR
    hashtags: tuple[str, ...]
    limit: int

    @property
    def text(self) -> str:
        return " ".join(f"#{tag}" for tag in self.hashtags)


@dataclass(frozen=True)
class Candidate:
    id: str
    url: str
    author: str
    caption: str
    hashtags: tuple[str, ...]
    created: int  # unix, секунды


class SearchError(Exception):
    """status видит клиент: auth_error, rate_limited, unavailable или invalid_response."""

    def __init__(self, status: str):
        super().__init__(status)
        self.status = status


class VideoSearch(Protocol):
    name: str

    async def search(self, query: VideoQuery) -> list[Candidate]:
        """Пустой список - ничего не нашлось. Любой сбой - SearchError."""


def parse_video(raw: dict) -> Candidate | None:
    """None, если из записи нельзя собрать безопасную ссылку."""
    video_id, author = str(raw.get("id", "")), str(raw.get("username", ""))
    if not VIDEO_ID.fullmatch(video_id) or not USERNAME.fullmatch(author):
        return None
    return Candidate(
        id=video_id,
        url=f"https://www.tiktok.com/@{author}/video/{video_id}",
        author=author,
        caption=" ".join(str(raw.get("video_description") or "").split())[:MAX_CAPTION],
        hashtags=tuple(str(tag) for tag in raw.get("hashtag_names") or ()),
        created=int(raw.get("create_time") or 0),
    )


class ResearchApi:
    name = "research_api"

    def __init__(self, key: str, secret: str, base_url: str = TIKTOK_URL):
        self.key, self.secret, self.base_url = key, secret, base_url
        self.token = ""
        self.token_until: datetime | None = None

    async def search(self, query: VideoQuery) -> list[Candidate]:
        today = telemetry.now().date()
        condition = {
            "operation": "IN",
            "field_name": "hashtag_name",
            "field_values": list(query.hashtags),
        }
        body = {
            "query": {"and": [condition]},
            "start_date": f"{today - timedelta(days=LOOKBACK_DAYS):%Y%m%d}",
            "end_date": f"{today:%Y%m%d}",
            "max_count": min(100, query.limit * 4),  # часть отсеется по уровню
        }
        try:
            async with httpx2.AsyncClient(base_url=self.base_url, timeout=TIMEOUT) as client:
                token = await self._token(client)
                response = await client.post(
                    "/v2/research/video/query/",
                    params={"fields": "id,video_description,create_time,username,hashtag_names"},
                    headers={"Authorization": f"Bearer {token}"},
                    json=body,
                )
            videos = self._read(response)["data"].get("videos") or []
            return [video for raw in videos if (video := parse_video(raw))]
        except httpx2.HTTPError:
            raise SearchError("unavailable") from None
        except (ValueError, KeyError, TypeError, AttributeError):
            raise SearchError("invalid_response") from None

    async def _token(self, client: httpx2.AsyncClient) -> str:
        now = telemetry.now()
        if self.token_until is None or now >= self.token_until:
            form = {
                "client_key": self.key,
                "client_secret": self.secret,
                "grant_type": "client_credentials",
            }
            data = self._read(await client.post("/v2/oauth/token/", data=form))
            if "access_token" not in data:  # отказ приходит и с кодом 200
                raise SearchError("auth_error")
            self.token = data["access_token"]
            self.token_until = now + timedelta(seconds=int(data["expires_in"]) - 60)
        return self.token

    def _read(self, response: httpx2.Response) -> dict:
        """Текст ошибки не пересказывается: в нём может оказаться ключ."""
        if response.status_code == 429:
            raise SearchError("rate_limited")
        if response.status_code in {401, 403}:
            self.token_until = None
            raise SearchError("auth_error")
        if response.status_code != 200:
            raise SearchError("unavailable")
        return response.json()


def load_search(env: Mapping[str, str], provider: str) -> VideoSearch | None:
    """None - поиск выключен, даже если ключи заданы."""
    if provider == "none":
        return None
    key, secret = env.get("TIKTOK_CLIENT_KEY", ""), env.get("TIKTOK_CLIENT_SECRET", "")
    if not key or not secret:
        raise RuntimeError(
            f"study_feed.yaml: tiktok.provider {provider} needs STUDY_TIKTOK_CLIENT_KEY "
            "and STUDY_TIKTOK_CLIENT_SECRET in .env"
        )
    return ResearchApi(key, secret, env.get("TIKTOK_BASE_URL", TIKTOK_URL))
