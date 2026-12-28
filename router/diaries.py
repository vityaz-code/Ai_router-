"""Дневники задач: diaries/<task-id>.md. Единственный источник контекста между исполнителями.

Разделы узнаются по строкам "## " без отступа. Чужой текст (модели, клиента) всегда
вставляется с отступом или цитатой, поэтому подделать раздел с фактами он не может.
Методы синхронные и без await внутри: чтение-изменение-запись не пересекаются.

Рядом лежит <task-id>.result.json - полный последний ответ исполнителя вместе с файлами:
соединение с клиентом может оборваться раньше, чем он его получит.
"""

import json
import os
import re
import uuid
from dataclasses import dataclass
from datetime import UTC, datetime
from pathlib import Path
from typing import Any, ClassVar

from secret_store import write_private
from workspaces import NAME, InvalidPath, NotFound, check_name

FACTS = "Проверенные факты (Gemini)"
SECTIONS = {
    "goal": "Цель",
    "facts": FACTS,
    "done": "Что сделано",
    "decisions": "Ключевые решения",
    "next_step": "Следующий шаг",
}
MAX_ENTRY_CHARS = 6000
# Сколько символов раздела попадает в контекст исполнителя. Остаются последние записи.
COMPACT_LIMITS = {"facts": 8000, "done": 6000, "decisions": 6000}
OMITTED = "(ранние записи опущены)"


class DiaryDamaged(Exception):
    pass


def now() -> str:
    return datetime.now(UTC).strftime("%Y-%m-%d %H:%M UTC")


def clip(text: str, limit: int = MAX_ENTRY_CHARS) -> str:
    text = text.strip()
    return text if len(text) <= limit else text[:limit] + " […]"


def quote(text: str) -> str:
    return "\n".join(f"> {line}".rstrip() for line in clip(text).splitlines())


@dataclass
class Diary:
    """Разделы и подписи переопределяются в подклассе (дневники понятий в study)."""

    SECTIONS: ClassVar[dict[str, str]] = SECTIONS
    COMPACT_LIMITS: ClassVar[dict[str, int]] = COMPACT_LIMITS
    OWNER: ClassVar[str] = "Проект"
    HEADING: ClassVar[str] = "Задача {}, проект {}"
    OMITTED: ClassVar[str] = OMITTED
    EMPTY: ClassVar[str] = "(пусто)"

    task_id: str
    project: str
    header: str
    sections: list[tuple[str, str]]  # (заголовок, текст); лишние разделы сохраняются как есть

    @classmethod
    def parse(cls, task_id: str, text: str) -> "Diary":
        header, *rest = re.split(r"^## (.+)$", text, flags=re.MULTILINE)
        titles = [title.strip() for title in rest[::2]]
        project = re.search(rf"^- {cls.OWNER}: (\S+)$", header, re.MULTILINE)
        if not project or any(titles.count(title) != 1 for title in cls.SECTIONS.values()):
            raise DiaryDamaged(f"diary {task_id}: required sections are missing or duplicated")
        bodies = [body.strip("\n") for body in rest[1::2]]
        return cls(task_id, project[1], header.strip("\n"), list(zip(titles, bodies, strict=True)))

    def render(self) -> str:
        parts = [self.header]
        parts += [f"## {title}\n\n{body}".rstrip() for title, body in self.sections]
        return "\n\n".join(parts) + "\n"

    def get(self, section: str) -> str:
        return dict(self.sections)[self.SECTIONS[section]]

    def set(self, section: str, body: str) -> None:
        title = self.SECTIONS[section]
        self.sections = [(t, body if t == title else b) for t, b in self.sections]

    def add(self, section: str, author: str, text: str) -> None:
        first, *rest = clip(text).splitlines() or [""]
        entry = "\n".join([f"- [{author}, {now()}] {first}", *(f"  {x}".rstrip() for x in rest)])
        self.set(section, f"{self.get(section)}\n{entry}".strip("\n"))

    def compact(self) -> str:
        """Дневник для контекста модели: цель, факты, решения и последние записи."""
        parts = [self.HEADING.format(self.task_id, self.project)]
        for section, title in self.SECTIONS.items():
            body = self.get(section)
            limit = self.COMPACT_LIMITS.get(section)
            if limit and len(body) > limit:
                kept: list[str] = []
                for entry in reversed(re.split(r"\n(?=- \[)", body)):
                    if kept and sum(map(len, kept)) + len(entry) > limit:
                        break
                    kept.insert(0, entry)
                body = "\n".join([self.OMITTED, *kept])
            parts.append(f"## {title}\n{body or self.EMPTY}")
        return "\n\n".join(parts)


class Diaries:
    def __init__(self, root: Path, template: str, diary_type: type[Diary] = Diary):
        self.root = root
        self.template = template
        self.diary_type = diary_type
        diary_type.parse(
            "_template", template.replace("<project>", "x")
        )  # шаблон обязан быть целым

    def _path(self, task_id: str) -> Path:
        return self.root / f"{check_name(task_id)}.md"

    def names(self) -> list[str]:
        with os.scandir(self.root) as entries:
            files = [Path(e.name) for e in entries if e.is_file(follow_symlinks=False)]
        return sorted(f.stem for f in files if f.suffix == ".md" and NAME.fullmatch(f.stem))

    def exists(self, task_id: str) -> bool:
        return os.path.lexists(self._path(task_id))

    def create(self, project: str, goal: str, task_id: str | None = None) -> Diary:
        if task_id is None:
            task_id = f"{datetime.now(UTC):%Y%m%d-%H%M%S}-{uuid.uuid4().hex[:6]}"
        if self.exists(task_id):
            raise InvalidPath(f"diary already exists: {task_id}")
        text = self.template.replace("<task-id>", task_id).replace("<project>", project)
        text = text.replace("<created>", now()).replace("<goal>", quote(goal))
        diary = self.diary_type.parse(task_id, text)
        self.save(diary)
        return diary

    @staticmethod
    def _read(path: Path, missing: str) -> str:
        try:
            fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
        except OSError:
            raise NotFound(missing) from None
        with os.fdopen(fd, encoding="utf-8") as file:
            return file.read()

    def read(self, task_id: str) -> str:
        return self._read(self._path(task_id), f"diary not found: {task_id}")

    def result_name(self, task_id: str) -> str:
        return f"{check_name(task_id)}.result.json"  # в имени задачи нет точки: дневник не задеть

    def save_result(self, task_id: str, result: dict[str, Any]) -> None:
        write_private(self.root / self.result_name(task_id), result)

    def load_result(self, task_id: str) -> dict[str, Any] | None:
        """None, если удачного ответа ещё не было."""
        try:
            text = self._read(self.root / self.result_name(task_id), "no result")
        except NotFound:
            return None
        try:
            return json.loads(text)
        except ValueError:
            raise DiaryDamaged(f"result of {task_id} is not valid JSON") from None

    def load(self, task_id: str) -> Diary:
        return self.diary_type.parse(task_id, self.read(task_id))

    def save(self, diary: Diary) -> None:
        path = self._path(diary.task_id)
        temporary = path.with_name(f".{uuid.uuid4().hex}.tmp")
        temporary.write_text(diary.render(), encoding="utf-8")
        temporary.replace(path)

    def add(self, task_id: str, section: str, author: str, text: str) -> Diary:
        """Перечитывает файл перед записью: дневник могли дополнить, пока шёл запрос к модели."""
        diary = self.load(task_id)
        if section == "next_step":
            diary.set("next_step", quote(text))
        else:
            diary.add(section, author, text)
        self.save(diary)
        return diary
