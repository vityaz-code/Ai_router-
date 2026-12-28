"""Формулы телеметрии и повторения: без моделей, сети и случайности."""

from datetime import UTC, date, datetime, timedelta

import pytest
import srs
import telemetry
from srs import SrsConfig
from telemetry import Log

T0 = datetime(2026, 12, 28, 10, 0, tzinfo=UTC)
CONFIG = SrsConfig(first=1, second=3, ease=2.0)
TODAY = date(2026, 12, 28)


def attempts(*values, step=5, latency=60_000):
    """(качество, задержка) через каждые step минут."""
    result = []
    for index, value in enumerate(values):
        quality, ms = value if isinstance(value, tuple) else (value, latency)
        at = (T0 + timedelta(minutes=step * index)).isoformat()
        result.append({"at": at, "quality": quality, "latency_ms": ms})
    return result


def after(items, minutes=0):
    return datetime.fromisoformat(items[-1]["at"]) + timedelta(minutes=minutes)


def test_ema():
    assert telemetry.ema(None, 0.4) == 0.4
    assert telemetry.ema(0.4, 1.0) == 0.7
    assert telemetry.ema(0.4, 1.0, hint=True) == 0.6
    assert telemetry.ema(None, 1.0, verified=False) == telemetry.UNVERIFIED_CAP
    assert telemetry.ema(0.95, 1.0, verified=False) == 0.95  # уже достигнутое не отнимается
    value = None
    for _ in range(50):  # на одних подсказках порог закрытия недостижим
        value = telemetry.ema(value, 1.0, hint=True)
    assert value == 0.8


def test_tier_goes_two_up_one_down():
    engine = telemetry.new_engine()
    tiers = []
    for quality in (0.9, 0.9, 0.9, 0.7, 0.9, 0.3, 0.1, 0.1, 0.1):
        engine = telemetry.advance(engine, quality, True)
        tiers.append(engine["tier"])
    assert tiers == [2, 3, 3, 3, 3, 2, 1, 1, 1]
    for _ in range(20):
        engine = telemetry.advance(engine, 1.0, True)
    assert engine["tier"] == telemetry.MAX_TIER


def test_hint_and_unverified_answers_do_not_promote():
    engine = telemetry.new_engine()
    for _ in range(4):
        engine = telemetry.advance(engine, 1.0, True, hint=True)
        engine = telemetry.advance(engine, 1.0, False, tag="calcul")
    assert (engine["tier"], engine["attempts"], engine["hints"]) == (2, 8, 4)
    assert engine["error_tags"] == {}


def test_error_tags_fade():
    engine = telemetry.advance(telemetry.new_engine(), 0.6, True, tag="calcul", latency_ms=1000)
    engine = telemetry.advance(engine, 0.6, True, tag="calcul", latency_ms=2000)
    assert engine["error_tags"] == {"calcul": 1.8} and engine["latency_ms"] == 1300
    assert telemetry.frequent_tag(engine) == "calcul"
    for _ in range(6):
        engine = telemetry.advance(engine, 0.6, True)
    assert telemetry.frequent_tag(engine) is None
    for _ in range(10):
        engine = telemetry.advance(engine, 0.6, True)
    assert engine["error_tags"] == {}


def test_planted_tag_rotates():
    known = ["a", "b", "c", "d"]
    engine = telemetry.new_engine() | {"error_tags": {"c": 2.0}}
    seen = [telemetry.tag_to_plant(engine | {"attempts": n}, known) for n in range(4)]
    assert seen == ["c", "a", "b", "c"]


def test_formats():
    formats = ["proof_first", "counterexample", "drill"]
    history = []
    for _ in range(6):  # без различий в весах форматы чередуются
        history.append(telemetry.pick_format(formats, {}, history))
    assert history == formats * 2
    assert telemetry.pick_format(formats, {"counterexample": 2.0}, []) == "counterexample"
    # Успешный формат берётся чаще, но не вытесняет остальные
    history = []
    for _ in range(12):
        history.append(telemetry.pick_format(formats, {"counterexample": 2.0}, history))
    assert history.count("counterexample") > history.count("drill") > 0
    assert telemetry.pick_format(formats, {"drill": 0.25}, [], tired=True) == "drill"
    assert telemetry.next_weight(1.0, 0.9, 0.5) == 1.2
    assert telemetry.next_weight(3.0, 1.0, 0.0) == telemetry.WEIGHT_MAX
    assert telemetry.next_weight(0.3, 0.0, 1.0) == telemetry.WEIGHT_MIN


def test_streak():
    streak = telemetry.next_streak({}, TODAY)
    assert telemetry.next_streak(streak, TODAY) == streak
    streak = telemetry.next_streak(streak, TODAY + timedelta(days=1))
    assert (streak["days"], streak["best"]) == (2, 2)
    assert telemetry.streak_days(streak, TODAY + timedelta(days=2)) == 2
    assert telemetry.streak_days(streak, TODAY + timedelta(days=3)) == 0
    streak = telemetry.next_streak(streak, TODAY + timedelta(days=5))
    assert (streak["days"], streak["best"]) == (1, 2)


def test_day_changes_at_local_midnight(tmp_path, monkeypatch):
    log = Log(tmp_path / "school.json", "Europe/Paris")
    monkeypatch.setattr(telemetry, "now", lambda: datetime(2026, 12, 28, 22, 59, tzinfo=UTC))
    assert log.today() == date(2026, 12, 28)
    monkeypatch.setattr(telemetry, "now", lambda: datetime(2026, 12, 28, 23, 1, tzinfo=UTC))
    assert log.today() == date(2026, 12, 29)


def test_fatigue_levels():
    assert telemetry.fatigue([], T0).level == "ok"
    calm = attempts(*[0.8] * 9)
    assert telemetry.fatigue(calm, after(calm)).level == "ok"
    falling = attempts(*[(0.9, 60_000)] * 6, *[(0.5, 90_000)] * 3)
    state = telemetry.fatigue(falling, after(falling))
    assert (state.level, state.quality_drop, state.latency_ratio) == ("tired", 0.4, 1.5)
    worse = attempts(*[(0.9, 60_000)] * 12, *[(0.3, 130_000)] * 3)
    state = telemetry.fatigue(worse, after(worse))
    assert state.level == "rest" and state.break_until
    # Перерыв снимает усталость
    assert telemetry.fatigue(worse, after(worse, 21)).level == "ok"


def test_long_session_needs_rest_even_when_all_is_well():
    long = attempts(*[1.0] * 10, step=10)
    assert telemetry.fatigue(long, after(long)).level == "rest"
    with_break = attempts(*[1.0] * 5, step=10)
    later = attempts(*[1.0] * 5, step=10)
    for attempt in later:
        moved = datetime.fromisoformat(attempt["at"]) + timedelta(minutes=80)
        attempt["at"] = moved.isoformat()
    joined = with_break + later
    assert telemetry.fatigue(joined, after(joined)).minutes == 41


def test_long_answer_is_not_a_break():
    session = attempts((0.8, 60_000), (0.8, 24 * 60_000), step=25)
    assert telemetry.fatigue(session, after(session)).minutes == 26
    session[1]["latency_ms"] = None
    assert telemetry.fatigue(session, after(session)).minutes == 0


@pytest.mark.parametrize("reported, expected", [(None, None), (5_000, 5_000), (999_999, 10_000)])
def test_reported_time_is_bounded_by_the_server(reported, expected):
    assert telemetry.answer_time(reported, T0.isoformat(), T0 + timedelta(seconds=10)) == expected


def test_log_is_bounded_and_separate(tmp_path):
    first, second = (Log(tmp_path / f"{n}.json", "Europe/Paris") for n in ("school", "languages"))
    for _ in range(telemetry.MAX_ATTEMPTS + 5):
        first.record("maths", "x", "standard", 0.9, True, expected=0.5, format="drill")
    assert len(first.load()["attempts"]) == telemetry.MAX_ATTEMPTS
    shown = first.public({"maths": ["drill", "proof_first"]})
    assert shown["format_weights"]["maths"] == {"drill": telemetry.WEIGHT_MAX, "proof_first": 1.0}
    assert len(shown["recent"]) == 10 and shown["streak_days"] == 1
    assert second.public({})["streak_days"] == 0


def test_srs():
    card = srs.new_card(CONFIG, TODAY)
    day, intervals = TODAY, []
    for _ in range(4):
        card = srs.review(card, 1.0, day, CONFIG)
        intervals.append(card["interval"])
        day = date.fromisoformat(card["due"])
    assert intervals == [1, 3, 7, 17]
    failed = srs.review(card, 0.3, day, CONFIG)
    assert (failed["interval"], failed["reps"], failed["lapses"]) == (1, 0, 1)
    assert failed["ease"] < card["ease"]


def test_srs_guards():
    card = srs.new_card(CONFIG, TODAY)
    tomorrow = (TODAY + timedelta(days=1)).isoformat()
    for change in ({"verified": False}, {"hint": True}):
        result = srs.review(card, 1.0, TODAY, CONFIG, **change)
        assert (result["due"], result["reps"], result["interval"]) == (tomorrow, 0, 0)
    later = card | {"due": tomorrow}
    assert srs.review(later, 1.0, TODAY, CONFIG) == later  # раньше срока интервал не растёт
