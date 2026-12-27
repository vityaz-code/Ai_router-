"""HTTP API отдела study: предметы, синхронизация, карантин, шаг обучения."""

import logging
import math
from collections.abc import Awaitable, Callable
from datetime import date
from typing import Annotated, Any, ClassVar, Literal

from diaries import DiaryDamaged
from dispatch import ChainFailed, Dispatcher
from facts import MARKER
from fastapi import APIRouter, Depends, Header, HTTPException
from fastapi.responses import JSONResponse, PlainTextResponse
from pydantic import Field, StringConstraints, model_validator
from settings import Settings, StrictModel
from state import Reservation, State
from study_adaptive import Choice, Graphs, Mastery, Tutor
from study_connectors import Connector
from study_subjects import Subjects
from study_sync import Sync
from workspaces import InvalidPath, NotFound

log = logging.getLogger("uvicorn.error")

Id = Annotated[str, StringConstraints(pattern=r"^[a-z][a-z0-9_]{0,39}$")]
Hex = Annotated[str, StringConstraints(pattern=r"^[0-9a-f]{12}$")]


class SyncRequest(StrictModel):
    force: bool = False  # повторить вход сразу после отказа в авторизации


class Decision(StrictModel):
    id: Hex
    action: Literal["assign", "merge", "separate", "due", "concept", "discard"]
    subject: Id | None = None
    item_id: Hex | None = None
    due: date | None = None
    concept: Id | None = None
    remember: bool = False  # assign: применять к этому названию предмета и дальше

    FIELDS: ClassVar[dict[str, str]] = {
        "assign": "subject",
        "merge": "item_id",
        "due": "due",
        "concept": "concept",
    }

    @model_validator(mode="after")
    def check(self):
        needed = self.FIELDS.get(self.action)
        for name in self.FIELDS.values():
            if (getattr(self, name) is not None) != (name == needed):
                raise ValueError(f"action {self.action!r} takes {needed or 'no value'}")
        return self

    @property
    def value(self) -> str | None:
        value = getattr(self, self.FIELDS.get(self.action, ""), None)
        return value.isoformat() if isinstance(value, date) else value


class StepRequest(StrictModel):
    subject: Id
    concept: Id | None = None  # без него: перепроверка, затем первый пробел


class AnswerRequest(StrictModel):
    subject: Id
    concept: Id
    step_id: Hex
    answer: Annotated[str, StringConstraints(strip_whitespace=True)] = Field(
        min_length=1, max_length=8000
    )


def study_router(
    settings: Settings, dispatcher: Dispatcher, state: State, connectors: list[Connector]
) -> APIRouter:
    subjects = Subjects(settings.config_dir / "study_subjects.yaml", settings.data_dir)
    graphs = Graphs(settings.department_dir / "skills", subjects)
    mastery = Mastery(subjects)
    tutor = Tutor(settings, dispatcher, state, subjects, graphs, mastery)
    sync = Sync(subjects, graphs, mastery, connectors)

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

    router = APIRouter(dependencies=[Depends(require_study), Depends(translate_errors)])

    @router.get("/v1/study/subjects")
    async def list_subjects():
        result = []
        for subject_id in subjects.active():
            config = subjects.require(subject_id)
            concepts = [
                {"id": c, "name": g.name, "level": g.level, "requires": g.requires}
                | mastery.public(mastery.get(subject_id, c))
                for c, g in graphs.concepts.get(subject_id, {}).items()
            ]
            result.append(
                {
                    "id": subject_id,
                    "name": config.name,
                    "tracks": config.tracks,
                    "concepts": concepts,
                }
            )
        return {"level": subjects.catalog.student.level, "subjects": result}

    @router.get("/v1/study/diaries/{subject}/{concept}")
    async def read_diary(subject: str, concept: str):
        subjects.require(subject)
        graphs.get(subject, concept)
        text = tutor.load_diary(subject, concept).render()
        return PlainTextResponse(text, media_type="text/markdown")

    # --- синхронизация ---

    @router.get("/v1/study/sync")
    async def sync_status():
        return sync.current()

    @router.post("/v1/study/sync")
    async def run_sync(body: SyncRequest):
        return await sync.run(body.force)

    @router.get("/v1/study/quarantine")
    async def list_quarantine():
        return {"entries": sync.quarantine()}

    @router.post("/v1/study/quarantine")
    async def resolve_quarantine(body: Decision):
        return await sync.resolve(body.id, body.action, body.value, body.remember)

    # --- обучение ---

    def choose(body: StepRequest) -> Choice:
        return tutor.choose(body.subject, body.concept)

    def ready(choice: Choice) -> bool:
        return choice.concept is not None and not choice.bridges

    def claim(reservation_id: str | None, reserve: Callable[[int], Reservation]) -> Reservation:
        if not settings.quotas.burst.enabled:
            return reserve(settings.share_limit)
        reservation = state.claim(reservation_id or "")
        if reservation is None:
            raise HTTPException(503, "quota reservation is missing or expired, retry")
        return reservation

    async def metered(
        reservation: Reservation, call: Callable[[], Awaitable[dict[str, Any]]]
    ) -> JSONResponse:
        try:
            if not reservation.allowed:
                raise HTTPException(429, "department token quota is exhausted for today (UTC)")
            result = await call()
        except ChainFailed as exc:
            wait = exc.retry_after
            headers = {"Retry-After": str(math.ceil(wait))} if wait else None
            raise HTTPException(
                503, "all providers are unavailable, retry later", headers
            ) from None
        finally:
            state.release(reservation)
        log.info("study status=%s provider=%s", result["status"], result["provider"])
        unverified = result["verification"] == MARKER
        header = {"X-Fact-Check": "unverified" if unverified else result["verification"]}
        return JSONResponse(result, headers=header)

    def reserve_step(body: StepRequest, choice: Choice, ceiling: int) -> Reservation:
        if not ready(choice):
            return state.reserve(0, 0, ceiling)  # моделей не понадобится
        return tutor.reserve_step(body.subject, choice.concept, ceiling)

    def reserve_answer(body: AnswerRequest, ceiling: int) -> Reservation:
        tutor.check_pending(body.subject, body.concept, body.step_id)
        return tutor.reserve_answer(body.subject, body.concept, body.answer, ceiling)

    @router.post("/internal/study/step/reserve")
    async def reserve_step_for_burst(body: StepRequest, x_quota_ceiling: Annotated[int, Header()]):
        """Только для gateway при включённом burst."""
        return {"reservation": state.park(reserve_step(body, choose(body), x_quota_ceiling))}

    @router.post("/internal/study/answer/reserve")
    async def reserve_answer_for_burst(
        body: AnswerRequest, x_quota_ceiling: Annotated[int, Header()]
    ):
        return {"reservation": state.park(reserve_answer(body, x_quota_ceiling))}

    @router.post("/v1/study/step")
    async def step(body: StepRequest, x_reservation: Annotated[str | None, Header()] = None):
        choice = choose(body)
        reservation = claim(x_reservation, lambda ceiling: reserve_step(body, choice, ceiling))
        if ready(choice):
            return await metered(reservation, lambda: tutor.step(choice, body.subject, reservation))
        state.release(reservation)
        if choice.concept is None:
            return {"status": "completed", "subject": body.subject}
        return {
            "status": "blocked",
            "subject": body.subject,
            "concept": choice.concept,
            "requires": [str(bridge) for bridge in choice.bridges],
        }

    @router.post("/v1/study/answer")
    async def answer(body: AnswerRequest, x_reservation: Annotated[str | None, Header()] = None):
        tutor.check_pending(body.subject, body.concept, body.step_id)
        reservation = claim(x_reservation, lambda ceiling: reserve_answer(body, ceiling))
        return await metered(
            reservation,
            lambda: tutor.answer(body.subject, body.concept, body.answer, reservation),
        )

    return router
