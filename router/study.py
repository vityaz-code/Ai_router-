"""HTTP API отдела study: предметы, синхронизация, карантин, шаг обучения."""

from datetime import date
from typing import Annotated, ClassVar, Literal

from dispatch import Dispatcher
from fastapi import APIRouter, Header
from fastapi.responses import PlainTextResponse
from metering import DEPENDENCIES, Hex, Id, Latency, Meter, ReservationId, Text
from pydantic import model_validator
from settings import Settings, StrictModel
from state import Reservation, State
from study_adaptive import Activity, Choice, Tutor
from study_modes import Boss, skill_tree
from study_sync import Sync
from telemetry import Log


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
    activity: Activity = "standard"
    ignore_fatigue: bool = False

    @model_validator(mode="after")
    def check(self):
        if self.activity == "raid" and self.concept:
            raise ValueError("a raid chooses its concepts itself")
        return self


class HintRequest(StrictModel):
    subject: Id
    concept: Id
    step_id: Hex


class AnswerRequest(HintRequest):
    answer: Text
    latency_ms: Latency | None = None  # сколько ученик думал, если клиент это знает
    error_tag: Id | None = None  # flaw_hunt: какую ошибку он нашёл


class BossRequest(StrictModel):
    subject: Id
    ignore_fatigue: bool = False


class BossAnswer(StrictModel):
    subject: Id
    boss_id: Hex
    answer: Text


def study_router(
    settings: Settings, dispatcher: Dispatcher, state: State, sync: Sync, log: Log
) -> APIRouter:
    subjects, graphs, mastery = sync.subjects, sync.graphs, sync.mastery
    tutor = Tutor(settings, dispatcher, state, subjects, graphs, mastery, log)
    boss = Boss(tutor)
    meter = Meter(settings, state)
    router = APIRouter(dependencies=DEPENDENCIES)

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

    @router.get("/v1/study/tree/{subject}")
    async def tree(subject: str):
        return skill_tree(tutor, subject)

    @router.get("/v1/study/telemetry")
    async def show_telemetry():
        """Всё, по чему движок принимает решения."""
        return log.public(graphs.formats)

    def choose(body: StepRequest) -> Choice:
        return tutor.choose(body.subject, body.concept, body.activity, body.ignore_fatigue)

    def reserve_step(body: StepRequest, choice: Choice, ceiling: int) -> Reservation:
        if not choice.ready:
            return state.reserve(0, 0, ceiling)  # моделей не понадобится
        return tutor.reserve_step(body.subject, choice.concept, choice.activity, ceiling)

    def reserve_answer(body: AnswerRequest, ceiling: int) -> Reservation:
        tutor.check_pending(body.subject, body.concept, body.step_id)
        return tutor.reserve_answer(body.subject, body.concept, body.answer, ceiling)

    def reserve_boss(body: BossRequest, ceiling: int) -> Reservation:
        if boss.halt(body.subject, body.ignore_fatigue):
            return state.reserve(0, 0, ceiling)
        return boss.reserve_start(body.subject, ceiling)

    def reserve_boss_answer(body: BossAnswer, ceiling: int) -> Reservation:
        boss.check_pending(body.subject, body.boss_id)
        return boss.reserve_answer(body.subject, body.answer, ceiling)

    # Только для gateway при включённом burst.
    Ceiling = Annotated[int, Header()]

    @router.post("/internal/study/step/reserve")
    async def reserve_step_for_burst(body: StepRequest, x_quota_ceiling: Ceiling):
        return {"reservation": state.park(reserve_step(body, choose(body), x_quota_ceiling))}

    @router.post("/internal/study/answer/reserve")
    async def reserve_answer_for_burst(body: AnswerRequest, x_quota_ceiling: Ceiling):
        return {"reservation": state.park(reserve_answer(body, x_quota_ceiling))}

    @router.post("/internal/study/boss/reserve")
    async def reserve_boss_for_burst(body: BossRequest, x_quota_ceiling: Ceiling):
        return {"reservation": state.park(reserve_boss(body, x_quota_ceiling))}

    @router.post("/internal/study/boss/answer/reserve")
    async def reserve_boss_answer_for_burst(body: BossAnswer, x_quota_ceiling: Ceiling):
        return {"reservation": state.park(reserve_boss_answer(body, x_quota_ceiling))}

    @router.post("/v1/study/step")
    async def step(body: StepRequest, x_reservation: ReservationId = None):
        choice = choose(body)
        reservation = meter.claim(
            x_reservation, lambda ceiling: reserve_step(body, choice, ceiling)
        )
        if choice.ready:
            return await meter.run(
                reservation, lambda: tutor.step(choice, body.subject, reservation)
            )
        state.release(reservation)
        if choice.halt:
            return {"status": choice.halt, "subject": body.subject}
        if choice.concept is None:
            return {"status": "completed", "subject": body.subject}
        return {
            "status": "blocked",
            "subject": body.subject,
            "concept": choice.concept,
            "requires": [str(bridge) for bridge in choice.bridges],
        }

    @router.post("/v1/study/hint")
    async def hint(body: HintRequest):
        return tutor.hint(body.subject, body.concept, body.step_id)

    @router.post("/v1/study/answer")
    async def answer(body: AnswerRequest, x_reservation: ReservationId = None):
        tutor.check_pending(body.subject, body.concept, body.step_id)
        reservation = meter.claim(x_reservation, lambda ceiling: reserve_answer(body, ceiling))
        return await meter.run(
            reservation,
            lambda: tutor.answer(
                body.subject,
                body.concept,
                body.answer,
                reservation,
                body.latency_ms,
                body.error_tag,
            ),
        )

    @router.post("/v1/study/boss")
    async def start_boss(body: BossRequest, x_reservation: ReservationId = None):
        """Повторный запрос до конца срока вернёт ту же контрольную с оставшимся временем."""
        ready = boss.halt(body.subject, body.ignore_fatigue)
        reservation = meter.claim(x_reservation, lambda ceiling: reserve_boss(body, ceiling))
        if ready:
            state.release(reservation)
            return ready
        return await meter.run(reservation, lambda: boss.start(body.subject, reservation))

    @router.post("/v1/study/boss/answer")
    async def answer_boss(body: BossAnswer, x_reservation: ReservationId = None):
        boss.check_pending(body.subject, body.boss_id)
        reservation = meter.claim(x_reservation, lambda ceiling: reserve_boss_answer(body, ceiling))
        return await meter.run(
            reservation, lambda: boss.answer(body.subject, body.answer, reservation)
        )

    return router
