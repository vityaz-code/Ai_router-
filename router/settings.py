"""Чтение и проверка конфигурации. Любая ошибка здесь останавливает запуск."""

import json
import re
from collections.abc import Mapping
from dataclasses import dataclass, field
from pathlib import Path
from typing import Annotated, Any, Literal

import yaml
from pydantic import BaseModel, ConfigDict, Field

DEPARTMENTS = {"coding", "study", "daily"}
FACT_CHECK = "fact_check"
LANGUAGES = "languages"
TRACKS = {"study": {LANGUAGES}}  # у кого внутри доли есть под-лимиты
API_KEY_VARS = {
    "anthropic": "ANTHROPIC_ACCOUNTS",
    "openai": "OPENAI_ACCOUNTS",
    "gemini": "GEMINI_ACCOUNTS",
}
OAUTH_VAR = "GEMINI_OAUTH_ACCOUNTS"
OAUTH_REQUIRED = {"client_id", "client_secret", "refresh_token"}
OAUTH_OPTIONAL = {"quota_project_id", "token_uri", "type"}


class StrictModel(BaseModel):
    model_config = ConfigDict(extra="forbid")


class ProviderConfig(StrictModel):
    api: Literal["anthropic", "openai", "gemini"]
    model: str
    effort: str | None = None


class Role(StrictModel):
    primary: str
    fallback: list[str] = []
    departments: set[str]
    fact_check: Literal["required", "optional"] = "optional"
    max_output_tokens: int = Field(ge=16)
    google_search: bool = False

    @property
    def chain(self) -> list[str]:
        return [self.primary, *self.fallback]


class RoutingTiers(StrictModel):
    version: Literal[2]
    providers: dict[str, ProviderConfig]
    roles: dict[str, Role]


class Burst(StrictModel):
    enabled: bool
    reserve_percent: int = Field(ge=0, le=100)


class DepartmentQuota(StrictModel):
    share_percent: int = Field(ge=0, le=100)
    # Дорожка -> процент доли отдела, который ей можно занять. Саму долю это не меняет.
    sublimits: dict[str, Annotated[int, Field(ge=1, le=100)]] = {}


class Quotas(StrictModel):
    version: Literal[2]
    daily_token_budget: int = Field(gt=0)
    burst: Burst
    departments: dict[str, DepartmentQuota]


@dataclass(frozen=True)
class Credential:
    """Аккаунт провайдера. Секрет не попадает в repr, а значит и в логи."""

    name: str
    api_key: str | None = field(default=None, repr=False)
    oauth: dict[str, str] | None = field(default=None, repr=False)
    source: Literal["env", "app"] = "env"  # .env или приложение, см. admin.py


@dataclass(frozen=True)
class Settings:
    department: str
    dispatcher_prompt: str
    config_dir: Path
    department_dir: Path
    providers: dict[str, ProviderConfig]
    roles: dict[str, Role]
    fact_check_role: Role
    quotas: Quotas
    credentials: dict[str, list[Credential]]
    state_dir: Path
    workspaces_dir: Path  # используется только в coding
    diaries_dir: Path
    data_dir: Path  # используется только в study

    @property
    def share_limit(self) -> int:
        share = self.quotas.departments[self.department].share_percent
        return self.quotas.daily_token_budget * share // 100

    def sublimit(self, track: str) -> int:
        """Считается от собственной доли отдела, даже когда включён burst."""
        percent = self.quotas.departments[self.department].sublimits[track]
        return self.share_limit * percent // 100


def _check_names(var: str, names: list[str]) -> None:
    # Значения в сообщения не попадают: опечатка в формате не должна выдать ключ в лог.
    if any(not re.fullmatch(r"[A-Za-z0-9_-]{1,40}", n) for n in names):
        raise RuntimeError(f"{var}: bad account name (allowed: letters, digits, _ and -)")
    if len(set(names)) != len(names):
        raise RuntimeError(f"{var}: account names must be unique")


def parse_api_keys(var: str, raw: str) -> list[Credential]:
    """'main=KEY1,backup=KEY2' -> аккаунты в порядке приоритета."""
    result = []
    for index, item in enumerate(filter(None, (p.strip() for p in raw.split(","))), 1):
        name, separator, key = item.partition("=")
        if not separator or not key.strip():
            raise RuntimeError(f"{var}: item {index} must look like name=key")
        result.append(Credential(name.strip(), api_key=key.strip()))
    _check_names(var, [c.name for c in result])
    return result


def parse_oauth(raw: str) -> list[Credential]:
    """'{"name": {"client_id": ..., "client_secret": ..., "refresh_token": ...}}'"""
    if not raw.strip():
        return []
    try:
        data = json.loads(raw)
    except ValueError:
        raise RuntimeError(f"{OAUTH_VAR}: not valid JSON") from None
    if not isinstance(data, dict):
        raise RuntimeError(f"{OAUTH_VAR}: must be an object: name -> credentials")
    result = []
    for index, (name, value) in enumerate(data.items(), 1):
        if (
            not isinstance(value, dict)
            or not OAUTH_REQUIRED <= set(value) <= OAUTH_REQUIRED | OAUTH_OPTIONAL
            or not all(isinstance(v, str) and v for v in value.values())
        ):
            raise RuntimeError(
                f"{OAUTH_VAR}: account {index} needs {sorted(OAUTH_REQUIRED)}, "
                f"optional {sorted(OAUTH_OPTIONAL)}"
            )
        result.append(Credential(name, oauth=value))
    _check_names(OAUTH_VAR, [c.name for c in result])
    return result


def load_credentials(env: Mapping[str, str]) -> dict[str, list[Credential]]:
    result = {api: parse_api_keys(var, env.get(var, "")) for api, var in API_KEY_VARS.items()}
    result["gemini"] += parse_oauth(env.get(OAUTH_VAR, ""))
    _check_names("GEMINI_ACCOUNTS + " + OAUTH_VAR, [c.name for c in result["gemini"]])
    return result


def _load_yaml(path: Path) -> Any:
    return yaml.safe_load(path.read_text(encoding="utf-8"))


def _check_routing(tiers: RoutingTiers) -> None:
    for name, role in tiers.roles.items():
        if unknown := role.departments - DEPARTMENTS:
            raise RuntimeError(f"routing_tiers.yaml: {name}: unknown departments {unknown}")
        if unknown := set(role.chain) - set(tiers.providers):
            raise RuntimeError(f"routing_tiers.yaml: {name}: unknown providers {unknown}")
        if role.google_search and any(tiers.providers[p].api != "gemini" for p in role.chain):
            raise RuntimeError(f"routing_tiers.yaml: {name}: google_search is Gemini-only")
    for name, provider in tiers.providers.items():
        if provider.effort and provider.api == "gemini":
            raise RuntimeError(f"routing_tiers.yaml: {name}: effort is not supported for gemini")
    fact_check = tiers.roles.get(FACT_CHECK)
    if (
        fact_check is None
        or fact_check.fallback
        or tiers.providers[fact_check.primary].api != "gemini"
        or fact_check.departments != DEPARTMENTS
    ):
        raise RuntimeError(
            "routing_tiers.yaml: fact_check must use Gemini, have no fallback "
            "and be available to every department"
        )


def load_settings(env: Mapping[str, str]) -> Settings:
    department = env.get("DEPARTMENT", "")
    if department not in DEPARTMENTS:
        raise RuntimeError(f"unknown DEPARTMENT: {department!r}")
    config_dir = Path(env.get("CONFIG_DIR", "/config"))

    tiers = RoutingTiers.model_validate(_load_yaml(config_dir / "routing_tiers.yaml"))
    _check_routing(tiers)

    quotas = Quotas.model_validate(_load_yaml(config_dir / "quotas.yaml"))
    if set(quotas.departments) != DEPARTMENTS:
        raise RuntimeError("quotas.yaml must list exactly: coding, study, daily")
    if sum(q.share_percent for q in quotas.departments.values()) != 100:
        raise RuntimeError("quotas.yaml: share_percent must add up to 100")
    for name, quota in quotas.departments.items():
        if set(quota.sublimits) != TRACKS.get(name, set()):
            expected = sorted(TRACKS.get(name, set())) or "nothing"
            raise RuntimeError(f"quotas.yaml: {name}: sublimits must list {expected}")

    department_dir = Path(env.get("DEPARTMENT_DIR", "/department"))
    prompt = department_dir / "dispatcher_prompt.md"
    return Settings(
        department=department,
        dispatcher_prompt=prompt.read_text(encoding="utf-8"),
        config_dir=config_dir,
        department_dir=department_dir,
        providers=tiers.providers,
        roles={n: r for n, r in tiers.roles.items() if department in r.departments},
        fact_check_role=tiers.roles[FACT_CHECK],
        quotas=quotas,
        credentials=load_credentials(env),
        state_dir=Path(env.get("STATE_DIR", "/state")),
        workspaces_dir=Path(env.get("WORKSPACES_DIR", "/workspaces")),
        diaries_dir=Path(env.get("DIARIES_DIR", "/diaries")),
        data_dir=Path(env.get("DATA_DIR", "/data")),
    )
