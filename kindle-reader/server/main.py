"""Local backend: page screenshot -> OCR word boxes -> speech with per-word timings."""

import asyncio
import base64
import binascii
import hashlib
import io
import os
import re
import time
import unicodedata
from collections import OrderedDict
from dataclasses import asdict, dataclass
from typing import Any, Hashable, Protocol

import edge_tts
import pytesseract
from fastapi import FastAPI, HTTPException
from PIL import Image, ImageOps
from pydantic import BaseModel, Field, model_validator
from starlette.middleware.trustedhost import TrustedHostMiddleware

# Tesseract's OpenMP threads can stall for 20+ s when other programs use the CPU.
# One thread is as fast on a single page. The tesseract process inherits this.
os.environ.setdefault("OMP_THREAD_LIMIT", "1")

TICKS_PER_SECOND = 10_000_000  # edge-tts reports time in 100 ns units
MAX_SKIP = 40  # letters of text that alignment may skip to match the next event
CACHED_PAGES = 64  # per cache; a page of speech is typically under 1 MB


# ---------------------------------------------------------------- OCR


@dataclass
class WordBox:
    text: str
    x: float
    y: float
    w: float
    h: float


class OCRError(RuntimeError):
    """OCR cannot run; the message tells the user how to fix it."""


class OCRProvider(Protocol):
    async def recognize(self, image: Image.Image, language: str) -> list[WordBox]:
        """Return words in reading order, in pixels of `image`.

        `language` is a two-letter code such as "fr". Raises OCRError.
        """
        ...

    async def status(self) -> dict:
        """Return {"available": bool, ...} for /health."""
        ...


class TesseractProvider:
    LANGUAGES = {
        "de": "deu", "en": "eng", "es": "spa", "fr": "fra",
        "it": "ita", "nl": "nld", "pl": "pol", "pt": "por",
    }
    MIN_CONFIDENCE = 30
    UPSCALE_BELOW_WIDTH = 2200  # text on 1x displays is too small for good OCR
    TIMEOUT_SECONDS = 20

    async def recognize(self, image: Image.Image, language: str) -> list[WordBox]:
        return await asyncio.to_thread(self._recognize, image, language)

    async def status(self) -> dict:
        try:
            languages = await asyncio.to_thread(pytesseract.get_languages)
        except (pytesseract.TesseractError, OSError) as error:
            return {"provider": "tesseract", "available": False, "error": str(error)}
        return {"provider": "tesseract", "available": True, "languages": languages}

    def _recognize(self, image: Image.Image, language: str) -> list[WordBox]:
        pack = self.LANGUAGES.get(language)
        if pack is None:
            raise OCRError(f"No OCR language is configured for '{language}' voices.")

        scale = 2 if image.width < self.UPSCALE_BELOW_WIDTH else 1
        gray = ImageOps.grayscale(image)
        if scale > 1:
            gray = gray.resize(
                (gray.width * scale, gray.height * scale), Image.Resampling.LANCZOS
            )

        try:
            if pack not in pytesseract.get_languages():
                raise OCRError(f"Tesseract language pack '{pack}' is not installed.")
            data = pytesseract.image_to_data(
                gray,
                lang=pack,
                output_type=pytesseract.Output.DICT,
                timeout=self.TIMEOUT_SECONDS,
            )
        except pytesseract.TesseractNotFoundError as error:
            raise OCRError("Tesseract is not installed or not on PATH.") from error
        except OCRError:
            raise
        except RuntimeError as error:  # TesseractError, or pytesseract's timeout
            raise OCRError(f"Tesseract failed: {error}") from error

        return [
            WordBox(text.strip(), x / scale, y / scale, w / scale, h / scale)
            for text, conf, x, y, w, h in zip(
                data["text"], data["conf"],
                data["left"], data["top"], data["width"], data["height"],
            )
            if self._is_word(text, float(conf))
        ]

    def _is_word(self, text: str, confidence: float) -> bool:
        # Tesseract scores some correctly read words near 0, so confidence only
        # filters stray marks: tokens with fewer than two letters or digits.
        if sum(c.isalnum() for c in text) >= 2:
            return True
        return bool(text.strip()) and confidence >= self.MIN_CONFIDENCE


# ---------------------------------------------------------------- speech


@dataclass
class Boundary:
    text: str
    start: float
    end: float


async def synthesize(text: str, voice: str, rate: str) -> tuple[bytes, list[Boundary]]:
    audio = bytearray()
    boundaries: list[Boundary] = []
    # edge-tts 7 emits SentenceBoundary events unless WordBoundary is requested.
    speech = edge_tts.Communicate(text, voice, rate=rate, boundary="WordBoundary")
    async for chunk in speech.stream():
        if chunk["type"] == "audio":
            audio += chunk["data"]
        elif chunk["type"] == "WordBoundary":
            start = chunk["offset"] / TICKS_PER_SECOND
            end = start + chunk["duration"] / TICKS_PER_SECOND
            boundaries.append(Boundary(chunk["text"], start, end))
    return bytes(audio), boundaries


# ---------------------------------------------------------------- alignment


# A French elision that OCR separated from its word: "l'" "hiver".
ELISION = re.compile(
    r"\W*(?:[cdjlmnst]|(?:jus|lors|puis|quoi)?qu)['’ʼ]", re.IGNORECASE
)
LIGATURES = str.maketrans({"œ": "oe", "æ": "ae"})


def build_text(words: list[WordBox]) -> tuple[str, list[tuple[int, int]]]:
    """Join words for speech and return each word's character span in the text.

    A word split across lines ("exem-" / "ple") is joined, so it is spoken whole.
    So is an elision that OCR separated from its word.
    """
    text = ""
    spans = []
    for i, word in enumerate(words):
        token = word.text
        following = words[i + 1] if i + 1 < len(words) else None
        split = (
            following is not None
            and len(token) > 1
            and token[-1] in "-‐\u00ad"
            and token[-2].isalpha()
            and "-" not in token[:-1]  # "a-t-" / "il" keeps its hyphen
            and following.text[0].islower()
            and following.x < word.x  # the next word starts a new line
        )
        if split:
            token = token[:-1]
        attached = split or (
            following is not None
            and (token[-1] == "-" and "-" in token[:-1] or ELISION.fullmatch(token))
            and following.text[0].isalpha()
        )
        spans.append((len(text), len(text) + len(token)))
        text += token if attached else token + " "
    return text.rstrip(), spans


def is_speakable(token: str) -> bool:
    """Whether the voice reads this aloud, unlike a lone "!" or "—"."""
    return any(c.isalnum() for c in token)


def _fold(text: str) -> tuple[str, list[int], set[int]]:
    """Reduce text to what OCR and the voice agree on: plain lowercase letters
    and digits. Case, accents, ligatures, apostrophes, hyphens and spaces go.

    Returns the folded text, the index in `text` of each folded character, and
    the folded positions where a word starts or ends.
    """
    folded = ""
    origin: list[int] = []
    edges = {0}
    for i, char in enumerate(text):
        plain = unicodedata.normalize("NFKD", char).casefold().translate(LIGATURES)
        # The apostrophe "ʼ" is a modifier letter (Lm), so isalnum() accepts it.
        letters = "".join(
            c for c in plain if c.isalnum() and unicodedata.category(c) != "Lm"
        )
        if letters:
            folded += letters
            origin += [i] * len(letters)
        elif unicodedata.category(char) not in ("Mn", "Cf"):
            edges.add(len(folded))  # a separator, not an accent or soft hyphen
    edges.add(len(folded))
    return folded, origin, edges


def _find(haystack: str, needle: str, edges: set[int], cursor: int) -> int:
    """Find the next whole-word match at or after `cursor`, or return -1.

    `cursor` itself counts as a word start, for voices that split a word.
    """
    limit = cursor + len(needle) + MAX_SKIP
    begin = haystack.find(needle, cursor, limit)
    while begin >= 0:
        if (begin == cursor or begin in edges) and begin + len(needle) in edges:
            return begin
        begin = haystack.find(needle, begin + 1, limit)
    return cursor if haystack.startswith(needle, cursor) else -1


def align(
    text: str, spans: list[tuple[int, int]], boundaries: list[Boundary]
) -> tuple[list[tuple[float, float]], int]:
    """Return a (start, end) time in seconds for every span, and how many words
    were matched to an event. The other times are estimates.

    Matching is by character position, so it also works when the voice splits a
    word ("l'" + "homme") or reads several as one ("10 000").
    """
    haystack, origin, edges = _fold(text)
    times: list[tuple[float, float] | None] = [None] * len(spans)
    cursor = 0
    first = 0
    for event in boundaries:
        needle = _fold(event.text)[0]
        found = _find(haystack, needle, edges, cursor) if needle else -1
        if found < 0:
            continue
        cursor = found + len(needle)
        begin, stop = origin[found], origin[cursor - 1] + 1
        while first < len(spans) and spans[first][1] <= begin:
            first += 1
        per_char = (event.end - event.start) / (stop - begin)
        for i in range(first, len(spans)):
            if spans[i][0] >= stop:
                break
            low, high = max(spans[i][0], begin), min(spans[i][1], stop)
            if low >= high:
                continue
            start = event.start + (low - begin) * per_char
            end = event.start + (high - begin) * per_char
            previous = times[i]
            times[i] = (previous[0] if previous else start, end)

    matched = sum(
        times[i] is not None and is_speakable(text[begin:stop])
        for i, (begin, stop) in enumerate(spans)
    )
    return _fill_gaps(times, boundaries[-1].end if boundaries else 0.0), matched


def _fill_gaps(
    times: list[tuple[float, float] | None], total: float
) -> list[tuple[float, float]]:
    """Spread words without an event evenly between their timed neighbours."""
    result = list(times)
    i = 0
    while i < len(result):
        if result[i] is not None:
            i += 1
            continue
        j = i
        while j < len(result) and result[j] is None:
            j += 1
        left = result[i - 1][1] if i else 0.0
        right = max(left, result[j][0] if j < len(result) else total)
        step = (right - left) / (j - i)
        for k in range(i, j):
            result[k] = (left + (k - i) * step, left + (k - i + 1) * step)
        i = j
    return result


# ---------------------------------------------------------------- cache


class LRUCache:
    """Keeps the `size` most recently used values. For use on the event loop only."""

    def __init__(self, size: int):
        self.size = size
        self.hits = 0
        self.misses = 0
        self._items: OrderedDict[Hashable, Any] = OrderedDict()

    def get(self, key: Hashable) -> Any | None:
        if key not in self._items:
            self.misses += 1
            return None
        self.hits += 1
        self._items.move_to_end(key)
        return self._items[key]

    def put(self, key: Hashable, value: Any) -> None:
        self._items[key] = value
        self._items.move_to_end(key)
        if len(self._items) > self.size:
            self._items.popitem(last=False)

    def stats(self) -> dict:
        return {
            "entries": len(self._items), "max_entries": self.size,
            "hits": self.hits, "misses": self.misses,
        }


# Two steps, so a new voice or rate reuses the OCR result, and a cosmetic change
# in the screenshot (a hovered button) still finds the speech for the same text.
ocr_cache = LRUCache(CACHED_PAGES)  # (page image hash, language) -> list[WordBox]
speech_cache = LRUCache(CACHED_PAGES)  # (page text hash, voice, rate) -> audio, events


def image_hash(image: Image.Image) -> str:
    return hashlib.sha256(repr(image.size).encode() + image.tobytes()).hexdigest()


# ---------------------------------------------------------------- API


class ReadPageRequest(BaseModel):
    image_base64: str = Field(min_length=1, max_length=40_000_000)
    crop_top: float = Field(0.08, ge=0, lt=1)
    crop_bottom: float = Field(0.08, ge=0, lt=1)
    voice: str = Field("fr-FR-DeniseNeural", pattern=r"^[a-z]{2,3}-[A-Za-z-]+Neural$")
    rate: str = Field("+0%", pattern=r"^[+-]\d{1,3}%$")

    @model_validator(mode="after")
    def crop_leaves_something(self):
        if self.crop_top + self.crop_bottom >= 1:
            raise ValueError("crop_top + crop_bottom must be below 1")
        return self


class TimedWord(BaseModel):
    """Box in pixels of the full, uncropped screenshot; times in seconds."""

    text: str
    x: float
    y: float
    w: float
    h: float
    start: float
    end: float


class ReadPageStats(BaseModel):
    ocr_ms: int | None  # None: taken from the cache
    tts_ms: int | None  # None: taken from the cache
    total_ms: int
    cache_hit: bool  # neither OCR nor speech had to run
    word_count: int  # without lone punctuation marks, which are not spoken
    aligned_count: int  # words timed by a speech event; the rest are estimated


class ReadPageResponse(BaseModel):
    audio_base64: str
    mime: str
    words: list[TimedWord]
    stats: ReadPageStats


def ms_since(start: float) -> int:
    return round((time.perf_counter() - start) * 1000)


app = FastAPI(title="Kindle page reader")
# No CORS headers on purpose: the extension does not need them, and websites must
# not be able to call this server. The host check blocks DNS rebinding.
app.add_middleware(TrustedHostMiddleware, allowed_hosts=["127.0.0.1", "localhost"])

ocr: OCRProvider = TesseractProvider()


def decode_image(encoded: str) -> Image.Image:
    if encoded.startswith("data:"):
        encoded = encoded.partition(",")[2]
    try:
        image = Image.open(io.BytesIO(base64.b64decode(encoded, validate=True)))
        return image.convert("RGB")
    except (binascii.Error, OSError, ValueError, Image.DecompressionBombError) as error:
        raise HTTPException(400, "image_base64 is not a readable image.") from error


@app.get("/health")
async def health() -> dict:
    return {
        "status": "ok",
        "ocr": await ocr.status(),
        "cache": {"ocr": ocr_cache.stats(), "speech": speech_cache.stats()},
    }


@app.post("/read-page")
async def read_page(request: ReadPageRequest) -> ReadPageResponse:
    started = time.perf_counter()
    ocr_ms = tts_ms = None
    image = await asyncio.to_thread(decode_image, request.image_base64)
    top = round(image.height * request.crop_top)
    bottom = image.height - round(image.height * request.crop_bottom)
    if bottom <= top:
        raise HTTPException(400, "Nothing is left of the image after cropping.")
    page = image.crop((0, top, image.width, bottom))

    language = request.voice.split("-")[0]
    page_key = (await asyncio.to_thread(image_hash, page), language)
    words = ocr_cache.get(page_key)
    if words is None:
        ocr_started = time.perf_counter()
        try:
            words = await ocr.recognize(page, language)
        except OCRError as error:
            raise HTTPException(503, str(error)) from error
        ocr_ms = ms_since(ocr_started)
        ocr_cache.put(page_key, words)
    word_count = sum(is_speakable(word.text) for word in words)
    if not word_count:
        raise HTTPException(422, "No text found on this page.")

    text, spans = build_text(words)
    text_hash = hashlib.sha256(text.encode()).hexdigest()
    speech_key = (text_hash, request.voice, request.rate)
    speech = speech_cache.get(speech_key)
    if speech is None:
        tts_started = time.perf_counter()
        try:
            speech = await synthesize(text, request.voice, request.rate)
        except Exception as error:  # edge-tts leaks aiohttp, SSL and its own errors
            raise HTTPException(502, f"Speech synthesis failed: {error}") from error
        if not all(speech):
            raise HTTPException(502, "Speech service returned no audio or word timings.")
        tts_ms = ms_since(tts_started)
        speech_cache.put(speech_key, speech)
    audio, boundaries = speech

    times, aligned_count = align(text, spans, boundaries)
    timed = []
    for word, (start, end) in zip(words, times):
        box = asdict(word) | {"y": word.y + top}
        timed.append(TimedWord(**box, start=round(start, 3), end=round(end, 3)))
    return ReadPageResponse(
        audio_base64=base64.b64encode(audio).decode(),
        mime="audio/mpeg",
        words=timed,
        stats=ReadPageStats(
            ocr_ms=ocr_ms,
            tts_ms=tts_ms,
            total_ms=ms_since(started),
            cache_hit=ocr_ms is None and tts_ms is None,
            word_count=word_count,
            aligned_count=aligned_count,
        ),
    )


if __name__ == "__main__":
    import uvicorn

    uvicorn.run(app, host="127.0.0.1", port=8000)
