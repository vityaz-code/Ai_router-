"""Общее для HTTP API отдела study: типы ID, разбор ошибок, резерв квоты вокруг вызова моделей."""

import logging
import math
from collections.abc import Awaitable, Callable
from typing import Annotated, Any

from diaries import DiaryDamaged
from dispatch import ChainFailed
from facts import MARKER
from fastapi import Depends, Header, HTTPException
from fastapi.responses import JSONResponse
from pydantic import Field, StringConstraints
from settings import Settings
from state import Reservation, State
from workspaces import InvalidPath, NotFound

log = logging.getLogger("uvicorn.error")

Id = Annotated[str, StringConstraints(pattern=r"^[a-z][a-z0-9_]{0,39}$")]
Hex = Annotated[str, StringConstraints(pattern=r"^[0-9a-f]{12}$")]
Text = Annotated[
    str, StringConstraints(strip_whitespace=True), Field(min_length=1, max_length=8000)
]
ReservationId = Annotated[str | None, Header()]
Latency = Annotated[int, Field(ge=0, le=86_400_000)]


def require_study(x_department: Annotated[str | None, Header()] = None) -> None:
    if x_department != "study":
        raise HTTPException(403, "wrong department")


async def translate_errors():
    try:
        yield
    except InvalidPath as exc:
        raise HTTPException(400, str(exc)) from None
    except NotFound as exc:
        raise HTTPException(404, str(exc)) from None
    except DiaryDamaged as exc:
        raise HTTPException(409, str(exc)) from None


DEPENDENCIES = [Depends(require_study), Depends(translate_errors)]


class Meter:
    def __init__(self, settings: Settings, state: State):
        self.settings = settings
        self.state = state

    def claim(
        self, reservation_id: str | None, reserve: Callable[[int], Reservation]
    ) -> Reservation:
        """При burst резерв заранее сделал gateway, иначе он делается здесь, в пределах доли."""
        if not self.settings.quotas.burst.enabled:
            return reserve(self.settings.share_limit)
        reservation = self.state.claim(reservation_id or "")
        if reservation is None:
            raise HTTPException(503, "quota reservation is missing or expired, retry")
        return reservation

    async def run(
        self, reservation: Reservation, call: Callable[[], Awaitable[dict[str, Any]]]
    ) -> JSONResponse:
        try:
            if not reservation.allowed:
                what = "department"
                if reservation.track_exhausted:
                    what = reservation.track
                raise HTTPException(429, f"{what} token quota is exhausted for today (UTC)")
            result = await call()
        except ChainFailed as exc:
            wait = exc.retry_after
            headers = {"Retry-After": str(math.ceil(wait))} if wait else None
            raise HTTPException(
                503, "all providers are unavailable, retry later", headers
            ) from None
        finally:
            self.state.release(reservation)
        log.info("study status=%s provider=%s", result["status"], result["provider"])
        unverified = result["verification"] == MARKER
        header = {"X-Fact-Check": "unverified" if unverified else result["verification"]}
        return JSONResponse(result, headers=header)
