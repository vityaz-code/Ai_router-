"""Kotlin-клиент из mobile-app против настоящих gateway и router.

Нужна JDK 21, поэтому по умолчанию пропускается: MOBILE_CONTRACT=1 pytest test_mobile_contract.py
"""

import os
import subprocess
from datetime import UTC, datetime, timedelta

import pytest
from conftest import ROOT
from test_stack import ADMIN_TOKEN, TOKENS, make_stack  # noqa: F401

pytestmark = pytest.mark.skipif(not os.environ.get("MOBILE_CONTRACT"), reason="needs a JDK")

ANSWERS = {
    "coding": '<summary>\nok\n</summary>\n<file path="a.txt">\ntext\n</file>',
    # Один ответ на оба запроса: и шаг, и оценка находят в нём свои блоки.
    "study": "<question>\nQ\n</question>\n<expected>\nE\n</expected>\n"
    "<scores>\nmethode: 0.5\n</scores>\n<feedback>\nBien\n</feedback>",
    # Gemini подтверждает всё, поэтому доступна контрольная. Здесь же языки.
    "modes": "<explanation>\nX\n</explanation>\n<question>\nQ\n</question>\n<expected>\nE\n</expected>\n"
    "<hint>\nH\n</hint>\n<scores>\nmethode: 0.9\nexactitude: 0.9\nusage: 0.8\nproduction: 0.7\n"
    "calcul_litteral: 0.9\nprobabilites: 0.4\n</scores>\n<feedback>\nBien\n</feedback>\n"
    "<error_tag>\ncalcul\n</error_tag>\n<title>\nT\n</title>\n<frames>\nappear | Hola | - | a\n"
    "build | Hay pan | Hay | b\nhighlight | Hay pan | pan | c\n</frames>",
    "daily": None,
    "admin": None,
}


@pytest.mark.parametrize("scenario", ANSWERS)
def test_client_speaks_the_real_contract(make_stack, mock, monkeypatch, scenario):  # noqa: F811
    if scenario == "study":
        oauth = f'{{"client_id":"i","client_secret":"s","refresh_token":"r","token_uri":"{mock.url}/token"}}'
        monkeypatch.setenv("CLASSROOM_OAUTH", oauth)
        monkeypatch.setenv("CLASSROOM_BASE_URL", mock.url)
    stack = make_stack(budget=10_000_000)
    today = datetime.now(UTC).isoformat()
    due = datetime.now() + timedelta(days=5)  # день ученика, см. conftest
    due = {"year": due.year, "month": due.month, "day": due.day}
    mock.set(
        {"gemini": "500"} if scenario == "study" else {},
        answer=ANSWERS[scenario],
        courses=[{"id": "1", "name": "Maths"}, {"id": "2", "name": "LV2"}],
        work={
            "1": [
                {"id": "1", "title": "DM 1", "dueDate": due},
                {"id": "3", "title": "DS de mathématiques", "dueDate": due},
            ],
            "2": [{"id": "2", "title": "DM 2", "dueDate": due}],
        },
        materials={
            "1": [
                {"id": "7", "title": "Suites : somme de termes", "creationTime": today},
                {"id": "8", "title": "Chapitre 4", "creationTime": today},
            ]
        },
    )
    env = os.environ | {"AIHUB_CONTRACT": stack.url, "AIHUB_SCENARIO": scenario}
    env |= {f"AIHUB_TOKEN_{d.upper()}": token for d, token in TOKENS.items()}
    env["AIHUB_TOKEN_ADMIN"] = ADMIN_TOKEN
    command = ["./gradlew", ":core:test", "--tests", "*ContractTest", "--console=plain"]
    result = subprocess.run(
        command, cwd=ROOT / "mobile-app", env=env, capture_output=True, text=True, timeout=600
    )
    assert result.returncode == 0, result.stdout[-3000:]
