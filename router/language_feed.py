"""Лента языков: анимированные объяснения вперемешку с учебными видео TikTok.

Опора ленты - animation_spec: кадры пишет модель, проверяет Gemini, рисует телефон. Видео -
дополнение: их содержимое никто не проверял, поэтому они всегда [UNVERIFIED] и никогда не
заменяют объяснения. Поиск выключен, пуст или сломан - лента остаётся с объяснениями.

Просмотр не меняет ни уровень, ни повторения: знание показывают только ответы.
"""

import asyncio
import logging
import math
import re
import uuid
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Annotated, Any, Literal

import gaps
import skills
import srs
import telemetry
import yaml
from diaries import DiaryDamaged
from facts import MARKER, block
from fastapi import APIRouter, Header, HTTPException
from languages import CODES, Code, LanguageTutor, lines
from metering import DEPENDENCIES, Id, Meter, ReservationId
from providers import Prompt
from pydantic import Field, StringConstraints
from settings import StrictModel
from state import Reservation
from study_adaptive import Exclusive
from telemetry import read_json, write_json
from video_search import Candidate, SearchError, VideoQuery, VideoSearch
from workspaces import plain_folder

log = logging.getLogger("uvicorn.error")

ANIMATION, TIKTOK = "animation_spec", "tiktok_educational"
SPEC_VERSION = 1
MOTIONS = ("appear", "build", "highlight")
MIN_FRAMES, MAX_FRAMES = 3, 8
MAX_TEXT, MAX_NOTE = 120, 200
PER_VIDEO = 2  # после скольких объяснений можно показать одно видео
LEVELS = ("A1", "A2", "B1", "B2", "C1", "C2")
LEVEL_MARK = re.compile(r"(?<![^\W_])([abc][12])(?![^\W_])", re.I)

ANIMATION_PROMPT = f"""
Сделай короткое анимированное объяснение этой конструкции, а не задание: от {MIN_FRAMES} до 7 кадров,
каждый следующий опирается на предыдущий. Начни с целой фразы из жизни, потом покажи, из чего она
собрана, закончи новой фразой с той же конструкцией.

Ответь этими блоками, теги отдельной строкой:
<title>
короткое название на языке объяснений
</title>
<frames>
по строке на кадр: движение | фраза | выделить | пояснение
</frames>

движение: appear - фраза появляется целиком, build - по словам, highlight - фраза из прошлого кадра
стоит на месте, а её часть выделяется.
фраза: на изучаемом языке, до 60 знаков.
выделить: точный отрывок этой фразы или -
пояснение: на языке объяснений, до 90 знаков; перевод или смысл.
Знак | внутри полей не используй."""


Hashtag = Annotated[str, StringConstraints(pattern=r"^\w{2,60}$")]


class AnimationConfig(StrictModel):
    ttl_hours: int = Field(ge=1, le=8760)


class TikTokConfig(StrictModel):
    provider: Literal["none", "research_api"]
    ttl_hours: int = Field(ge=1, le=720)  # условия TikTok: обновлять данные не реже раза в 30 дней
    daily_requests: int = Field(ge=1, le=1000)
    retry_minutes: int = Field(ge=1, le=1440)
    max_candidates: int = Field(ge=1, le=20)


class LanguageFeed(StrictModel):
    cefr: Literal[LEVELS]
    hashtags: Annotated[list[Hashtag], Field(min_length=1, max_length=10)]


class FeedConfig(StrictModel):
    version: Literal[1]
    animation: AnimationConfig
    tiktok: TikTokConfig
    languages: dict[Code, LanguageFeed]


def load_feed_config(path: Path) -> FeedConfig:
    config = FeedConfig.model_validate(yaml.safe_load(path.read_text(encoding="utf-8")))
    if set(config.languages) != set(CODES):
        raise RuntimeError(f"study_feed.yaml must list exactly: {', '.join(CODES)}")
    return config


# --- разбор и порядок ---


def parse_frames(text: str) -> list[dict[str, Any]]:
    """Негодная строка пропускается. Время кадра считается по длине текста, а не со слов модели."""
    frames = []
    for motion, phrase, mark, note in lines(text, "|", 4):
        if len(phrase) > MAX_TEXT or len(note) > MAX_NOTE:
            continue
        motion = motion.strip("`*").lower()
        mark = mark if mark in phrase and mark != "-" else None
        if motion not in MOTIONS or (motion == "highlight" and not mark):
            motion = "appear"
        frames.append(
            {
                "motion": motion,
                "text": phrase,
                "highlight": mark,
                "caption": note,
                "ms": min(8000, 1500 + 60 * (len(phrase) + len(note))),
            }
        )
    return frames[:MAX_FRAMES]


def stated_level(candidate: Candidate, target: str) -> str | None:
    """Уровень, который автор назвал сам. Если их несколько - ближайший к нужному."""
    text = " ".join((candidate.caption, *candidate.hashtags))
    found = {mark.upper() for mark in LEVEL_MARK.findall(text)}
    return min(sorted(found), key=lambda name: distance(name, target), default=None)


def distance(one: str, other: str) -> int:
    return abs(LEVELS.index(one) - LEVELS.index(other))


def rank_videos(
    found: list[Candidate], target: str, limit: int
) -> list[tuple[Candidate, str | None]]:
    """Сначала видео названного уровня, затем без уровня, затем соседнего; внутри - новые."""

    def order(entry: tuple[Candidate, str | None]) -> tuple[float, int]:
        candidate, stated = entry
        return 0.5 if stated is None else distance(stated, target), -candidate.created

    unique = {video.id: video for video in found}.values()
    rated = [(video, stated_level(video, target)) for video in unique]
    close = [e for e in rated if e[1] is None or distance(e[1], target) <= 1]
    return sorted(close, key=order)[:limit]


def mix(animations: list[dict], videos: list[dict]) -> list[dict]:
    """Одно видео после каждых PER_VIDEO объяснений и не больше одного в конце."""
    videos, result = iter(videos), []
    for index, animation in enumerate(animations, 1):
        result.append(animation)
        if index % PER_VIDEO == 0 and (video := next(videos, None)):
            result.append(video)
    if len(animations) % PER_VIDEO or not animations:
        result += [video] if (video := next(videos, None)) else []
    return result


class Feed:
    def __init__(self, tutor: LanguageTutor, config: FeedConfig, search: VideoSearch | None):
        self.tutor = tutor
        self.config = config
        self.search = search
        self.lock = asyncio.Lock()  # два открытия ленты сразу - один поиск

    # --- хранение ---

    def _path(self, name: str) -> Path:
        return plain_folder(self.tutor.settings.data_dir / "feed") / f"{name}.json"

    def _load(self, code: str) -> dict[str, Any]:
        """animations: конструкция -> карточка; videos: последний поиск."""
        return {"animations": {}, "videos": None} | self._read(f"lang_{code}")

    def _read(self, name: str) -> dict[str, Any]:
        """Это кэш, а не дневник: повреждённый файл не должен закрыть ленту."""
        try:
            return read_json(self._path(name), name)
        except DiaryDamaged:
            log.warning("feed cache %s is damaged, starting anew", name)
            return {}

    def _save(self, code: str, data: dict[str, Any]) -> None:
        """Просроченное не только не показывается, но и не хранится."""
        live = {i: a for i, a in data["animations"].items() if remaining(a) > 0}
        videos = data["videos"] if data["videos"] and remaining(data["videos"]) > 0 else None
        write_json(self._path(f"lang_{code}"), {"animations": live, "videos": videos})

    # --- выбор ---

    def priorities(self, code: str) -> dict[str, str]:
        """Конструкция -> почему она в ленте, по важности. Закрытых (рано, i+1) здесь нет."""
        tutor, pack = self.tutor, self.tutor.packs[code]
        data, today = tutor.memory.load(code), tutor.log.today()
        errors = {c["item"] for c in data["cards"].values() if srs.is_due(c["srs"], today)}
        order = [*pack.queue, "started"]
        kinds = {}
        for item_id in pack.items:
            node = tutor.memory.item(data, item_id)
            if node["srs"] is None:
                if tutor.missing(code, data, item_id):
                    continue
                kinds[item_id] = "new"
            elif srs.is_due(node["srs"], today):
                kinds[item_id] = "due"
            else:
                kinds[item_id] = "error" if item_id in errors else "started"
        return dict(sorted(kinds.items(), key=lambda entry: order.index(entry[1])))

    def target(self, code: str, item_id: str | None) -> str:
        """Выбранное (или то, что нужно до него), иначе важнейшее без живого объяснения."""
        if item_id:
            self.tutor.item(code, item_id)
            data = self.tutor.memory.load(code)
            return self.tutor.missing(code, data, item_id) or item_id
        items, animations = list(self.priorities(code)), self._load(code)["animations"]
        left = {i: remaining(animations[i]) if i in animations else 0 for i in items}
        return min(items, key=lambda i: max(0, left[i]))

    # --- лента ---

    def open_gaps(self, code: str) -> dict[str, dict[str, Any]]:
        """Пробелы, которыми уже можно заниматься, важные первыми. Закрытое по i+1 пропускается."""
        ranked = gaps.rank([u for u in self.tutor.gap_units(code) if not u["missing"]])
        return {unit["item"]: unit for unit in ranked}

    async def show(
        self, code: str, focus: str | None = None, train: bool = False
    ) -> dict[str, Any]:
        """Моделей не вызывает и квоту не тратит.

        train - тренировка: первыми идут карточки навыка focus (без него - главного пробела),
        затем остальные пробелы по важности.
        """
        lacks = self.open_gaps(code)
        if train and focus is None:
            focus = next(iter(lacks), None)
        following = self.target(code, focus)
        status = await self._refresh_videos(code)
        data, kinds = self._load(code), self.priorities(code)
        if train:
            places = {item: place for place, item in enumerate(lacks)}

            def order(entry: tuple[str, str]) -> tuple[bool, int]:
                return entry[0] != following, places.get(entry[0], len(places))

            kinds = dict(sorted(kinds.items(), key=order))
        animations = [
            self._public(code, data["animations"][i])
            | {"kind": kinds[i], "gap": lacks[i]["kind"] if i in lacks else None}
            for i in kinds
            if i in data["animations"] and remaining(data["animations"][i]) > 0
        ]
        found = data["videos"]
        videos = []
        if self.search and found and remaining(found) > 0:
            dates = {k: found[k] for k in ("created_at", "expires_at")}
            videos = [self._public(code, video | dates) for video in found["items"]]
        return {
            "language": code,
            "level": self.config.languages[code].cefr,
            "items": mix(animations, videos),
            "next": {"item": following, "title": self.tutor.item(code, following).title},
            "tiktok": {"status": status},
        }

    def _public(self, code: str, card: dict[str, Any]) -> dict[str, Any]:
        """Навык есть только у объяснения: к какой конструкции относится видео, никто не проверял."""
        shown = card | {"language": code, "ttl_seconds": remaining(card)}
        if item := card.get("item"):
            node = self.tutor.memory.item(self.tutor.memory.load(code), item)
            skill = self.tutor.skill(code, item, node)
            shown |= {
                "skill_id": skill["id"],
                "target_tier": skills.target_tier(skill),
                "skill": skill,
            }
        return shown

    # --- видео ---

    async def _refresh_videos(self, code: str) -> str:
        """Статус поиска. Ошибка остаётся статусом: лента без видео всё равно работает."""
        if self.search is None:
            return "disabled"
        async with self.lock:
            settings, language = self.config.tiktok, self.config.languages[code]
            query = VideoQuery(
                code, language.cefr, tuple(language.hashtags), settings.max_candidates
            )
            cached = self._load(code)["videos"]
            if (
                cached
                and remaining(cached) > 0
                and cached["query"] == f"{query.level} {query.text}"
            ):
                return "ok" if cached["items"] else "empty"

            now, day = telemetry.now(), telemetry.now().date().isoformat()
            path = self._path("search")
            limits = {"day": day, "used": 0} | self._read("search")
            if limits["day"] != day:
                limits |= {"day": day, "used": 0}
            if (pause := limits.get("paused_until")) and now < datetime.fromisoformat(pause):
                return limits["reason"]
            if limits["used"] >= settings.daily_requests:
                return "rate_limited"
            # Счётчик пишется до запроса: сбой посреди него не даёт лишней попытки.
            limits = {"day": day, "used": limits["used"] + 1}
            write_json(path, limits)
            try:
                found = await self.search.search(query)
            except SearchError as exc:
                log.warning("video search %s failed: %s", self.search.name, exc.status)
                pause = now + timedelta(minutes=settings.retry_minutes)
                write_json(path, limits | {"paused_until": stamp(pause), "reason": exc.status})
                return exc.status
            items = [
                self._video(video, stated, query)
                for video, stated in rank_videos(found, query.level, query.limit)
            ]
            data = self._load(code)
            data["videos"] = {
                "query": f"{query.level} {query.text}",
                "created_at": stamp(now),
                "expires_at": stamp(now + timedelta(hours=settings.ttl_hours)),
                "items": items,
            }
            self._save(code, data)
            log.info("video search %s language=%s kept=%d", self.search.name, code, len(items))
            return "ok" if items else "empty"

    def _video(self, video: Candidate, stated: str | None, query: VideoQuery) -> dict[str, Any]:
        return {
            "type": TIKTOK,
            "id": video.id,
            "title": video.caption or f"@{video.author}",
            "level": stated or query.level,
            "level_source": "author" if stated else "query",
            "query": query.text,
            "source_url": video.url,
            "author": video.author,
            "verification": MARKER,
        }

    # --- объяснение ---

    def _prompt(self, code: str, item_id: str) -> Prompt:
        tutor = self.tutor
        content = (
            f"{tutor.header(code, item_id)}\nУровень CEFR: {self.config.languages[code].cefr}\n"
            f"Уже знает: {'; '.join(tutor.known(code, item_id)) or 'ничего'}"
        )
        return Prompt(tutor.system + ANIMATION_PROMPT, [{"role": "user", "content": content}])

    def reserve(self, code: str, item_id: str, ceiling: int) -> Reservation:
        return self.tutor.reserve(self._prompt(code, item_id), ceiling)

    async def animate(self, code: str, item_id: str, reservation: Reservation) -> dict[str, Any]:
        with Exclusive(self.tutor.running, (f"feed_{code}", item_id)):
            prompt = self._prompt(code, item_id)
            provider, text, answer = await self.tutor.ask(code, prompt, reservation)
            check, frames = answer.fact_check, parse_frames(block(text, "frames"))
            if len(frames) < MIN_FRAMES or answer.finish_reason != "stop":
                raise HTTPException(502, "the model returned an incomplete animation, retry")
            item, now = self.tutor.item(code, item_id), telemetry.now()
            disputed = check.status == "disputed"
            # Метка, которую модель поставила сама, важнее согласия проверяющего.
            verified = check.status == "verified" and MARKER not in text
            card = {
                "type": ANIMATION,
                "id": uuid.uuid4().hex[:12],
                "item": item_id,
                "title": block(text, "title").splitlines()[0][:80]
                if block(text, "title")
                else item.title,
                "level": self.config.languages[code].cefr,
                "level_source": "course",
                "verification": "verified" if verified else MARKER,
                "provider": provider,
                "created_at": stamp(now),
                "expires_at": stamp(now + timedelta(hours=self.config.animation.ttl_hours)),
                "animation_spec": {"version": SPEC_VERSION, "frames": frames},
            }
            if not disputed:
                data = self._load(code)
                data["animations"][item_id] = card
                self._save(code, data)
            return {
                "status": "disputed" if disputed else "animation",
                "language": code,
                "item": item_id,
                "card": None if disputed else self._public(code, card),
                "answer_check": {
                    "status": check.status,
                    "reason": check.reason,
                    "notes": check.notes if disputed else None,
                },
                "verification": "disputed" if disputed else card["verification"],
                "provider": provider,
                "usage": {"total_tokens": answer.prompt_tokens + answer.completion_tokens},
            }


def stamp(moment: datetime) -> str:
    return moment.astimezone(UTC).isoformat(timespec="seconds")


def remaining(entry: dict[str, Any]) -> int:
    """Секунд до конца срока; 0 - просрочено."""
    left = datetime.fromisoformat(entry["expires_at"]) - telemetry.now()
    return max(0, math.ceil(left.total_seconds()))


class AnimationRequest(StrictModel):
    language: Code
    item: Id | None = None  # без него - важнейшая конструкция без объяснения


def feed_router(tutor: LanguageTutor, config: FeedConfig, search: VideoSearch | None) -> APIRouter:
    feed, state = Feed(tutor, config, search), tutor.state
    meter = Meter(tutor.settings, state)
    router = APIRouter(dependencies=DEPENDENCIES)

    @router.get("/v1/study/languages/feed/{language}")
    async def show(language: Code):
        return await feed.show(language)

    @router.get("/v1/study/languages/feed/{language}/gaps")
    async def practice_gaps(language: Code):
        return await feed.show(language, train=True)

    @router.get("/v1/study/languages/feed/{language}/{item}")
    async def practice(language: Code, item: str):
        return await feed.show(language, item, train=True)

    @router.post("/internal/study/languages/feed/animation/reserve")
    async def reserve_for_burst(body: AnimationRequest, x_quota_ceiling: Annotated[int, Header()]):
        item = feed.target(body.language, body.item)
        return {"reservation": state.park(feed.reserve(body.language, item, x_quota_ceiling))}

    @router.post("/v1/study/languages/feed/animation")
    async def animate(body: AnimationRequest, x_reservation: ReservationId = None):
        item = feed.target(body.language, body.item)
        reservation = meter.claim(
            x_reservation, lambda ceiling: feed.reserve(body.language, item, ceiling)
        )
        return await meter.run(reservation, lambda: feed.animate(body.language, item, reservation))

    return router
