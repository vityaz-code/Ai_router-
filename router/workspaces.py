"""Изолированные папки проектов отдела coding.

Каждый путь открывается по компонентам от корня проекта с O_NOFOLLOW: ни "..", ни
симлинк внутри проекта (например, из распакованного архива) не выводят наружу, и
между проверкой и открытием путь нельзя подменить.
"""

import os
import re
import stat
import uuid
from collections.abc import Iterator
from contextlib import contextmanager
from pathlib import Path

NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9_-]{0,63}")
MAX_FILE_BYTES = 256 * 1024
OPEN_DIR = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW


class InvalidPath(Exception):
    """Недопустимое имя или путь."""


class NotFound(Exception):
    pass


def plain_folder(path: Path) -> Path:
    """Создаёт папку отдела study. Симлинк на чужую папку отклоняется."""
    path.mkdir(parents=True, exist_ok=True)
    for part in (path.parent, path):
        if not stat.S_ISDIR(os.lstat(part).st_mode):
            raise InvalidPath(f"not a plain directory: {path.parent.name}/{path.name}")
    return path


def check_name(name: str) -> str:
    if not NAME.fullmatch(name):
        raise InvalidPath("name must match [A-Za-z0-9][A-Za-z0-9_-]{0,63}")
    return name


def split_path(path: str) -> list[str]:
    parts = path.split("/")
    if any(part in {"", ".", ".."} for part in parts):
        raise InvalidPath(f"path must be relative and stay inside the project: {path!r}")
    if "\\" in path or not path.isprintable():
        raise InvalidPath(f"path contains forbidden characters: {path!r}")
    # Запись в .git/hooks - это выполнение чужого кода при следующей команде git.
    if any(part.lower() == ".git" for part in parts):
        raise InvalidPath(f".git is not accessible: {path!r}")
    return parts


class Workspaces:
    def __init__(self, root: Path):
        self.root = root

    def create(self, project: str) -> bool:
        """True, если проект создан, False, если он уже был."""
        try:
            os.mkdir(self.root / check_name(project), 0o755)
        except FileExistsError:
            self.require(project)
            return False
        return True

    def names(self) -> list[str]:
        with os.scandir(self.root) as entries:
            return sorted(
                e.name
                for e in entries
                if e.is_dir(follow_symlinks=False) and NAME.fullmatch(e.name)
            )

    def require(self, project: str) -> None:
        with self._directory(project, []):
            pass

    @contextmanager
    def _directory(self, project: str, parts: list[str], create: bool = False) -> Iterator[int]:
        """Дескриптор папки внутри проекта. Симлинк в любом компоненте - ошибка."""
        try:
            fd = os.open(self.root / check_name(project), OPEN_DIR)
        except OSError:
            raise NotFound(f"project not found: {project}") from None
        try:
            for part in parts:
                if create:
                    try:
                        os.mkdir(part, 0o755, dir_fd=fd)
                    except FileExistsError:
                        pass
                try:
                    child = os.open(part, OPEN_DIR, dir_fd=fd)
                except FileNotFoundError:
                    raise NotFound(f"directory not found: {part}") from None
                except OSError:
                    raise InvalidPath(f"not a plain directory: {part}") from None
                os.close(fd)
                fd = child
            yield fd
        finally:
            os.close(fd)

    def read(self, project: str, path: str) -> str:
        *folders, name = split_path(path)
        with self._directory(project, folders) as directory:
            try:
                # O_NONBLOCK: открытие FIFO не должно подвесить router.
                flags = os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK
                fd = os.open(name, flags, dir_fd=directory)
            except FileNotFoundError:
                raise NotFound(f"file not found: {path}") from None
            except OSError:
                raise InvalidPath(f"not a readable regular file: {path}") from None
            with os.fdopen(fd, "rb") as file:
                if not stat.S_ISREG(os.fstat(file.fileno()).st_mode):
                    raise InvalidPath(f"not a regular file: {path}")
                data = file.read(MAX_FILE_BYTES + 1)
        if len(data) > MAX_FILE_BYTES:
            raise InvalidPath(f"file is larger than {MAX_FILE_BYTES} bytes: {path}")
        try:
            return data.decode()
        except UnicodeDecodeError:
            raise InvalidPath(f"not a UTF-8 text file: {path}") from None

    def write(self, project: str, path: str, content: str) -> None:
        """Атомарная замена файла; права существующего файла сохраняются."""
        *folders, name = split_path(path)
        with self._directory(project, folders, create=True) as directory:
            mode = 0o644
            try:
                current = os.stat(name, dir_fd=directory, follow_symlinks=False)
                if not stat.S_ISREG(current.st_mode):
                    raise InvalidPath(f"not a regular file: {path}")
                mode = stat.S_IMODE(current.st_mode)
            except FileNotFoundError:
                pass
            temporary = f".{uuid.uuid4().hex}.tmp"
            flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW
            fd = os.open(temporary, flags, mode, dir_fd=directory)
            try:
                with os.fdopen(fd, "w", encoding="utf-8", newline="") as file:
                    file.write(content)
                os.chmod(temporary, mode, dir_fd=directory)
                os.replace(temporary, name, src_dir_fd=directory, dst_dir_fd=directory)
            except BaseException:
                os.unlink(temporary, dir_fd=directory)
                raise
