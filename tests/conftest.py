import os
import socket
import subprocess
import sys
import time
from pathlib import Path

import httpx
import pytest
import yaml

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "router"))

# День ученика. Иначе между полуночью в Париже и полуночью UTC тесты с датами падают.
os.environ["TZ"] = "Europe/Paris"
time.tzset()

SECRETS = {"anthropic": "sk-ant-SECRET", "openai": "sk-oai-SECRET", "gemini": "AIza-SECRET"}
ACCOUNT_ENV = {
    f"{api.upper()}_ACCOUNTS": f"main={secret}-1,backup={secret}-2"
    for api, secret in SECRETS.items()
}


def free_port() -> int:
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def base_env(mock_url: str) -> dict[str, str]:
    env = {k: v for k, v in os.environ.items() if "proxy" not in k.lower()}
    return env | {
        "ANTHROPIC_BASE_URL": mock_url,
        "OPENAI_BASE_URL": f"{mock_url}/v1",
        "GOOGLE_GEMINI_BASE_URL": mock_url,
    }


def start_server(args: list[str], port: int, env: dict[str, str], log: Path) -> subprocess.Popen:
    with log.open("wb") as output:
        return subprocess.Popen(
            [sys.executable, "-m", "uvicorn", *args, "--port", str(port)],
            env=env,
            stdout=output,
            stderr=subprocess.STDOUT,
        )


def wait_ready(url: str, process: subprocess.Popen) -> None:
    for _ in range(300):
        if process.poll() is not None:
            raise RuntimeError(f"{url} exited with code {process.returncode}, see its log")
        try:
            if httpx.get(f"{url}/healthz", trust_env=False).status_code == 200:
                return
        except httpx.TransportError:
            pass
        time.sleep(0.1)
    raise RuntimeError(f"{url} did not start")


class Mock:
    def __init__(self, url: str):
        self.url = url

    def set(self, modes: dict[str, str] | None = None, **options) -> None:
        httpx.post(f"{self.url}/_mock", json={"modes": modes or {}, **options}, trust_env=False)

    def calls(self) -> list[dict]:
        return httpx.get(f"{self.url}/_mock", trust_env=False).json()

    def apis(self) -> list[str]:
        return [c["api"] for c in self.calls()]


@pytest.fixture(scope="session")
def mock_server(tmp_path_factory):
    port = free_port()
    url = f"http://127.0.0.1:{port}"
    args = ["mock_providers:app", "--app-dir", str(ROOT / "tests")]
    process = start_server(args, port, base_env(url), tmp_path_factory.mktemp("mock") / "log")
    try:
        wait_ready(url, process)
        yield Mock(url)
    finally:
        process.terminate()
        process.wait()


@pytest.fixture
def mock(mock_server):
    mock_server.set()
    return mock_server


@pytest.fixture
def config_dir(tmp_path):
    """Копия боевого конфига; write_quotas меняет только бюджет и burst."""
    directory = tmp_path / "config"
    directory.mkdir()
    for name in ("routing_tiers.yaml", "quotas.yaml", "study_subjects.yaml", "study_feed.yaml"):
        (directory / name).write_text((ROOT / "config" / name).read_text())
    return directory


def write_quotas(directory: Path, budget: int, burst: bool = False, reserve: int = 50) -> None:
    path = directory / "quotas.yaml"
    quotas = yaml.safe_load(path.read_text())
    quotas["daily_token_budget"] = budget
    quotas["burst"] = {"enabled": burst, "reserve_percent": reserve}
    path.write_text(yaml.safe_dump(quotas))
