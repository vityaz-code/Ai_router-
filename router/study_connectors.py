"""Школьные источники: PRONOTE, Google Classroom, почта по IMAP. Только чтение.

Каждый адаптер отдаёт одинаковые Record либо SourceError с видом сбоя: пустой список
означает "источник ответил, записей нет" и никогда не означает сбой.
Адаптеры синхронные, sync запускает их в отдельных потоках.
"""

import contextlib
import email
import email.policy
import hashlib
import imaplib
import json
import logging
import re
import ssl
from collections.abc import Callable, Mapping
from dataclasses import dataclass, field, replace
from datetime import UTC, date, datetime, timedelta
from email.utils import parseaddr, parsedate_to_datetime
from pathlib import Path
from typing import Literal, Protocol
from zoneinfo import ZoneInfo

import httpx2
from google.auth.exceptions import RefreshError, TransportError
from google.auth.transport.requests import Request as GoogleRequest
from google.oauth2.credentials import Credentials
from secret_store import write_private
from study_subjects import normalize, words

PARIS = ZoneInfo("Europe/Paris")
TIMEOUT = 30
MAX_TEXT = 8000
SOURCES = ("pronote", "classroom", "mail")
LESSON_SOURCES = ("pronote", "classroom")  # у почты ленты уроков нет
LESSON_DAYS = 90  # учителя заполняют cahier de textes и задним числом
MAX_LESSON_TEXT = 2000

Kind = Literal["homework", "test", "grade", "message", "lesson"]
log = logging.getLogger("uvicorn.error")


class SourceError(Exception):
    """kind: auth_error - вход отклонён или токен протух; unavailable - источник не отвечает;
    invalid_response - ответил не тем, что ожидалось."""

    def __init__(self, kind: Literal["auth_error", "unavailable", "invalid_response"], detail: str):
        super().__init__(f"{kind}: {detail}")
        self.kind, self.detail = kind, detail


@dataclass(frozen=True)
class Record:
    """Единый формат записи. Даты - строки ISO, по парижскому календарю."""

    source: str
    kind: Kind
    label: str  # название предмета, как его дал источник
    title: str
    text: str = ""
    key: str | None = None  # постоянный ID; у PRONOTE его нет, его назначает sync
    due: str | None = None
    published: str | None = None
    grade: float | None = None
    out_of: float | None = None
    attachments: tuple[tuple[str, str | None], ...] = ()  # (название, ссылка)

    @classmethod
    def load(cls, data: dict) -> "Record":
        return cls(**{**data, "attachments": tuple(map(tuple, data["attachments"]))})


@dataclass
class Fetched:
    records: list[Record]
    warnings: list[str] = field(default_factory=list)  # не пусто - прочитано не всё
    # Какие прежние записи относятся к непрочитанной части: их нельзя считать удалёнными.
    unread: list[Callable[[Record], bool]] = field(default_factory=list)
    # Le cours - отдельная лента, в records её нет. None - не прочитана, прежняя остаётся.
    lessons: list[Record] | None = None


@dataclass(frozen=True)
class Window:
    start: date
    end: date


class Connector(Protocol):
    name: str
    fingerprint: str  # меняется вместе с учётными данными

    def fetch(self, window: Window) -> Fetched: ...


def fingerprint(*values: str) -> str:
    return hashlib.sha256("\0".join(values).encode()).hexdigest()[:16]


def short_id(value: str) -> str:
    return hashlib.sha256(value.encode()).hexdigest()[:12]


def lessons_since() -> date:
    return datetime.now(PARIS).date() - timedelta(days=LESSON_DAYS)


def first_line(text: str) -> str:
    line = next((x.strip() for x in text.splitlines() if x.strip()), "")
    return line if len(line) <= 120 else line[:119] + "…"


def html_text(html: str) -> str:
    """Текст с переводами строк между блоками: иначе слова соседних строк слипаются."""
    from bs4 import BeautifulSoup

    text = BeautifulSoup(html, "html.parser").get_text("\n")
    return "\n".join(line.strip() for line in text.splitlines() if line.strip())


def is_test(text: str) -> bool:
    pattern = (
        r"\b(controle|interro|interrogation|devoir surveille|evaluation|eval|examen|bac blanc)\b"
    )
    # DS только заглавными: строчное "ds" в переписке значит "dans".
    return bool(re.search(pattern, normalize(text))) or "DS" in words(text)


# --- PRONOTE ---


def limit_requests_timeout() -> None:
    """pronotepy вызывает requests без таймаута: молчащий сервер подвесил бы поток навсегда."""
    from requests.adapters import HTTPAdapter

    if getattr(HTTPAdapter.send, "limited", False):
        return
    original = HTTPAdapter.send

    def send(self, request, stream=False, timeout=None, **kwargs):
        return original(self, request, stream=stream, timeout=timeout or TIMEOUT, **kwargs)

    send.limited = True
    HTTPAdapter.send = send


def parse_grade(value: str | None) -> float | None:
    """'12,5' -> 12.5; 'Absent', 'Dispense' и подобное -> None."""
    try:
        return float((value or "").replace(",", "."))
    except ValueError:
        return None


class PronoteConnector:
    """Неофициальный клиент pronotepy: логин и пароль (в том числе через ENT) или токен из QR."""

    name = "pronote"

    def __init__(self, config: dict[str, str], token_path: Path):
        self.config = config
        self.token_path = token_path
        self.fingerprint = fingerprint(*(f"{k}={v}" for k, v in sorted(config.items())))
        # Имя ребёнка и PIN сюда не входят: их правка не возвращает к жизни исходный токен.
        self.seed = fingerprint(config.get("token", ""))

    def fetch(self, window: Window) -> Fetched:
        import pronotepy
        import requests

        limit_requests_timeout()
        client = None
        try:
            client = self._login(pronotepy)
            return self._read(pronotepy, client, window)
        except (
            pronotepy.CryptoError,
            pronotepy.ENTLoginError,
            pronotepy.MFAError,
            pronotepy.ChildNotFound,
        ) as exc:
            raise SourceError("auth_error", type(exc).__name__) from None
        except requests.RequestException as exc:
            raise SourceError("unavailable", type(exc).__name__) from None
        except pronotepy.PronoteAPIError as exc:
            code = exc.pronote_error_code
            raise SourceError(
                "unavailable", f"PRONOTE error {code or type(exc).__name__}"
            ) from None
        except (pronotepy.DataError, KeyError, ValueError, TypeError, AttributeError) as exc:
            raise SourceError("invalid_response", type(exc).__name__) from None
        finally:
            if client is not None:
                self._save_token(client)
                client.communication.session.close()

    def _login(self, pronotepy):
        config = self.config
        cls = pronotepy.ParentClient if config["account"] == "parent" else pronotepy.Client
        pin = {"account_pin": config.get("pin"), "device_name": "ai-hub"}
        if config.get("token"):
            client = self._keeping_token(cls).token_login(**self._token(), **pin)
        else:
            ent = None
            if config.get("ent"):
                import pronotepy.ent

                ent = getattr(pronotepy.ent, config["ent"])
            client = cls(config["url"], config["username"], config["password"], ent, **pin)
        if not client.logged_in:
            raise SourceError("auth_error", "login rejected")
        if config.get("child"):
            client.set_child(config["child"])
        return client

    def _keeping_token(self, cls):
        """Клиент, который сохраняет новый токен, как только PRONOTE его выдал.

        pronotepy после входа делает ещё запросы прямо в конструкторе. Если такой запрос
        упадёт, объекта клиента не будет, а старый токен уже использован.
        """
        connector = self

        class Client(cls):
            def post(self, function_name, *args, **kwargs):
                response = super().post(function_name, *args, **kwargs)
                if function_name == "Authentification":
                    token = response["dataSec"]["data"].get("jetonConnexionAppliMobile")
                    if token:
                        connector._save_token(self, token)
                return response

        return Client

    def _token(self) -> dict[str, str]:
        """Токен одноразовый: каждый вход выдаёт следующий, он хранится в STATE_DIR."""
        with contextlib.suppress(OSError, ValueError, KeyError):
            saved = json.loads(self.token_path.read_text())
            if saved["seed"] == self.seed:
                return saved["credentials"]
        return json.loads(self.config["token"])

    def _save_token(self, client, token: str | None = None) -> None:
        if not self.config.get("token"):
            return
        credentials = client.export_credentials()
        if token:
            credentials["password"] = token
        write_private(self.token_path, {"seed": self.seed, "credentials": credentials})

    def _read(self, pronotepy, client, window: Window) -> Fetched:
        result = Fetched([])
        for item in client.homework(window.start, window.end):
            result.records.append(self._homework(item))
        known = frozenset((r.label, r.due) for r in result.records if r.kind == "test")
        tests = set(known)
        today = date.today().isoformat()

        def optional(name: str, read, owns: Callable[[Record], bool]) -> None:
            # Школа может закрыть вкладку. Домашние задания из-за этого терять нельзя.
            try:
                result.records.extend(read())
            except (pronotepy.PronoteAPIError, pronotepy.DataError, KeyError) as exc:
                result.warnings.append(f"{name} unavailable: {type(exc).__name__}")
                result.unread.append(owns)

        def from_lessons(old: Record) -> bool:
            # Контрольная из расписания приходит без текста, из домашних заданий - с текстом.
            fresh = (old.due or "") >= today and (old.label, old.due) not in known
            return old.kind == "test" and not old.text and fresh

        def lessons():
            until = min(window.end, date.today() + timedelta(days=21))
            for lesson in client.lessons(date.today(), until):
                due = lesson.start.date().isoformat()
                if not lesson.test or lesson.canceled or not lesson.subject:
                    continue
                if (lesson.subject.name, due) not in tests:
                    tests.add((lesson.subject.name, due))
                    yield Record("pronote", "test", lesson.subject.name, "Contrôle", due=due)

        optional("tests", lambda: list(lessons()), from_lessons)
        optional(
            "grades",
            lambda: [self._grade(g) for g in client.current_period.grades],
            lambda old: old.kind == "grade",
        )
        try:
            result.lessons = self._lessons(client)
        except Exception as exc:
            # Уроки читаются последними и никогда не стоят заданий, что бы ни ответил PRONOTE.
            result.warnings.append(f"cours unavailable: {type(exc).__name__}")
        return result

    @staticmethod
    def _lessons(client) -> list[Record]:
        """Содержание прошедших уроков из cahier de textes, одним запросом на все недели.

        Lesson.content в pronotepy не подходит: он делает запрос на каждый урок и ищет его по
        номеру, а номер у еженедельного урока один на все недели. Предмет и дата есть в записи.
        """
        today = datetime.now(PARIS).date()
        start = max(lessons_since(), client.start_day)
        if start > today:
            return []
        weeks = f"[{client.get_week(start)}..{client.get_week(today)}]"
        answer = client.post("PageCahierDeTexte", 89, {"domaine": {"_T": 8, "V": weeks}})
        result: dict[str, Record] = {}
        for entry in answer["dataSec"]["data"]["ListeCahierDeTextes"]["V"]:
            moment = entry["Date"]["V"]
            day = datetime.strptime(moment[:10], "%d/%m/%Y").date()
            contents = entry["listeContenus"]["V"]
            if not contents or not start <= day <= today:  # учитель может заполнить и будущее
                continue
            label = entry["Matiere"]["V"]["L"]
            titles, texts, files, test = [], [], [], False
            for content in contents:
                title = (content.get("L") or "").strip()
                text = html_text((content.get("descriptif") or {}).get("V") or "")
                category = ((content.get("categorie") or {}).get("V") or {}).get("L") or ""
                test = test or is_test(category) or "devoir sur table" in normalize(category)
                titles += [title] if title else []
                texts += [text] if text and text != title else []
                files += [(f["L"], None) for f in content["ListePieceJointe"]["V"]]
            text = "\n".join([*titles[1:], *texts])
            if not titles and not text and not files and not test:
                continue
            record = Record(
                "pronote",
                "test" if test else "lesson",
                label,
                first_line(titles[0] if titles else text) or "Cours sans titre",
                text[:MAX_LESSON_TEXT],
                published=day.isoformat(),
                attachments=tuple(files),
            )
            # Постоянного ID нет. Время и предмет одни и те же, даже когда учитель правит текст.
            key, extra = f"{moment}|{label}", 1
            while key in result:  # два урока группы в один час
                extra += 1
                key = f"{moment}|{label}|{extra}"
            result[key] = replace(record, key=key)
        return list(result.values())

    @staticmethod
    def _homework(item) -> Record:
        text = item.description.strip()
        # У файлов PRONOTE ссылка живёт одну сессию, поэтому сохраняется только имя.
        files = tuple((f.name, f.url if f.type == 0 else None) for f in item.files)
        return Record(
            "pronote",
            "test" if is_test(text) else "homework",
            item.subject.name,
            first_line(text) or "Travail à faire",
            text[:MAX_TEXT],
            due=item.date.isoformat(),
            attachments=files,
        )

    @staticmethod
    def _grade(item) -> Record:
        return Record(
            "pronote",
            "grade",
            item.subject.name,
            first_line(item.comment or "") or "Note",
            published=item.date.isoformat(),
            grade=parse_grade(item.grade),
            out_of=parse_grade(item.out_of),
        )


# --- Google Classroom ---


class ClassroomConnector:
    name = "classroom"

    def __init__(self, oauth: dict[str, str], base_url: str):
        self.base_url = base_url
        secrets = ("client_id", "client_secret", "refresh_token")
        self.fingerprint = fingerprint(*(oauth[name] for name in secrets))
        self.credentials = Credentials(
            token=None,
            refresh_token=oauth["refresh_token"],
            client_id=oauth["client_id"],
            client_secret=oauth["client_secret"],
            token_uri=oauth.get("token_uri", "https://oauth2.googleapis.com/token"),
        )

    def fetch(self, window: Window) -> Fetched:
        try:
            if not self.credentials.valid:
                self.credentials.refresh(GoogleRequest())
        except RefreshError as exc:
            kind = "unavailable" if exc.retryable else "auth_error"
            raise SourceError(kind, "token refresh failed") from None
        except TransportError:
            raise SourceError("unavailable", "token refresh failed") from None

        headers = {"Authorization": f"Bearer {self.credentials.token}"}
        records = []
        try:
            with httpx2.Client(base_url=self.base_url, headers=headers, timeout=TIMEOUT) as client:
                courses = self._pages(
                    client, "/v1/courses", "courses", studentId="me", courseStates="ACTIVE"
                )
                for course in courses:
                    records += self._course(client, course, window)
                result = Fetched(records)
                try:
                    result.lessons = [r for c in courses for r in self._lessons(client, c)]
                except SourceError as exc:
                    hint = (
                        ", sign in again and allow class materials" if "403" in exc.detail else ""
                    )
                    result.warnings.append(f"cours unavailable: {exc.detail}{hint}")
                except (httpx2.HTTPError, KeyError, ValueError, TypeError, AttributeError) as exc:
                    result.warnings.append(f"cours unavailable: {type(exc).__name__}")
        except httpx2.HTTPError as exc:
            raise SourceError("unavailable", type(exc).__name__) from None
        except (KeyError, ValueError, TypeError, AttributeError) as exc:
            raise SourceError("invalid_response", type(exc).__name__) from None
        return result

    def _lessons(self, client: httpx2.Client, course: dict) -> list[Record]:
        """Материалы учителя. Нужен свой scope: со старым входом Google отвечает 403."""
        path, start = f"/v1/courses/{course['id']}/courseWorkMaterials", lessons_since().isoformat()
        result = []
        for item in self._pages(client, path, "courseWorkMaterial"):
            published = (item.get("scheduledTime") or item["creationTime"])[:10]
            if published < start:
                continue
            result.append(
                Record(
                    self.name,
                    "lesson",
                    course["name"],
                    first_line(item["title"]),
                    item.get("description", "")[:MAX_LESSON_TEXT],
                    key=f"{course['id']}/{item['id']}/cours",
                    published=published,
                    attachments=self._attachments(item),
                )
            )
        return result

    @staticmethod
    def _pages(client: httpx2.Client, path: str, field_name: str, **params) -> list[dict]:
        result: list[dict] = []
        while True:
            response = client.get(path, params=params)
            code = response.status_code
            if code in {401, 403}:
                raise SourceError("auth_error", f"HTTP {code}")
            if code == 429 or code >= 500:
                raise SourceError("unavailable", f"HTTP {code}")
            if code != 200:
                raise SourceError("invalid_response", f"HTTP {code}")
            data = response.json()
            result += data.get(field_name, [])
            if not data.get("nextPageToken"):
                return result
            params["pageToken"] = data["nextPageToken"]

    def _course(self, client: httpx2.Client, course: dict, window: Window) -> list[Record]:
        path = f"/v1/courses/{course['id']}/courseWork"
        records = []
        titles = {}
        for work in self._pages(client, path, "courseWork"):
            titles[work["id"]] = work
            due = self._due(work)
            relevant = due or (work.get("updateTime") or "")[:10]
            if not window.start.isoformat() <= relevant <= window.end.isoformat():
                continue
            title, text = work["title"], work.get("description", "")
            records.append(
                Record(
                    self.name,
                    "test" if is_test(title) else "homework",
                    course["name"],
                    first_line(title),
                    text[:MAX_TEXT],
                    key=f"{course['id']}/{work['id']}",
                    due=due,
                    published=(work.get("creationTime") or "")[:10] or None,
                    attachments=self._attachments(work),
                )
            )
        submissions = self._pages(
            client,
            f"{path}/-/studentSubmissions",
            "studentSubmissions",
            userId="me",
            states="RETURNED",
        )
        for item in submissions:
            work = titles.get(item["courseWorkId"])
            if work and item.get("assignedGrade") is not None and work.get("maxPoints"):
                records.append(
                    Record(
                        self.name,
                        "grade",
                        course["name"],
                        first_line(work["title"]),
                        key=f"{course['id']}/{work['id']}/grade",
                        published=(item.get("updateTime") or "")[:10] or None,
                        grade=float(item["assignedGrade"]),
                        out_of=float(work["maxPoints"]),
                    )
                )
        return records

    @staticmethod
    def _due(work: dict) -> str | None:
        """Срок приходит в UTC: 22:59 UTC зимой - это ещё тот же день в Париже, 23:30 - уже нет."""
        if not (day := work.get("dueDate")):
            return None
        date_utc = datetime(day["year"], day["month"], day["day"], tzinfo=UTC)
        if not (time := work.get("dueTime")):
            return date_utc.date().isoformat()
        # Нулевые поля API опускает.
        moment = date_utc.replace(hour=time.get("hours", 0), minute=time.get("minutes", 0))
        return moment.astimezone(PARIS).date().isoformat()

    @staticmethod
    def _attachments(work: dict) -> tuple[tuple[str, str | None], ...]:
        result = []
        for material in work.get("materials", []):
            for kind, value in material.items():
                if kind == "driveFile":
                    value = value.get("driveFile", {})
                url = value.get("alternateLink") or value.get("url") or value.get("formUrl")
                result.append((value.get("title") or url or kind, url))
        return tuple(result)


# --- почта ---

MONTHS = (
    "janvier", "fevrier", "mars", "avril", "mai", "juin", "juillet", "aout",
    "septembre", "octobre", "novembre", "decembre",
)  # fmt: skip
HOMEWORK_WORDS = re.compile(
    r"\b(devoirs?|exercices?|exos?|dm|a rendre|a faire|redaction|dissertation)\b"
)
MAX_MESSAGES = 200
MAX_MESSAGE_BYTES = 256 * 1024
YEAR_GAP_DAYS = 120  # "12/01" в октябре - это следующий год, а "12/09" в сентябре - прошедший урок


def find_due(text: str, published: date) -> str | None:
    """'pour le mardi 12/01' или 'avant le 12 janvier'. Недавно прошедшая дата - не срок."""
    numeric = r"(\d{1,2}) (\d{1,2})(?: (20\d\d))?"
    named = rf"(\d{{1,2}})(?:er)? ({'|'.join(MONTHS)})(?: (20\d\d))?"
    prefix = (
        r"\b(?:pour|avant|au|a rendre) (?:le )?(?:(?:lun|mar|mercre|jeu|vendre|same)di |dimanche )?"
    )
    flat = normalize(text)
    found = set()
    for pattern in (numeric, named):
        for match in re.finditer(prefix + pattern + r"\b", flat):
            day, month, year = match.groups()
            month = int(month) if month.isdigit() else MONTHS.index(month) + 1
            try:
                due = date(int(year or published.year), month, int(day))
                if not year and (published - due).days > YEAR_GAP_DAYS:
                    due = due.replace(year=due.year + 1)
            except ValueError:
                continue
            if due < published:
                continue
            found.add(due.isoformat())
    return found.pop() if len(found) == 1 else None  # две разные даты - не угадываем


class ImapConnector:
    """Читает папку, не меняя флаги. Письма не из списка отправителей не загружаются."""

    name = "mail"

    def __init__(self, config: dict[str, str]):
        self.config = config
        self.senders = [s.strip().lower() for s in config["senders"].split(",") if s.strip()]
        self.fingerprint = fingerprint(config["host"], config["user"], config["password"])

    def allowed(self, sender: str) -> bool:
        return any(
            sender.endswith(rule) if rule.startswith("@") else sender == rule
            for rule in self.senders
        )

    def fetch(self, window: Window) -> Fetched:
        config = self.config
        try:
            context = ssl.create_default_context()
            port = int(config["port"])
            box = imaplib.IMAP4_SSL(config["host"], port, ssl_context=context, timeout=TIMEOUT)
        except (OSError, imaplib.IMAP4.error) as exc:
            raise SourceError("unavailable", type(exc).__name__) from None
        try:
            try:
                box.login(config["user"], config["password"])
            except imaplib.IMAP4.abort:
                raise
            except imaplib.IMAP4.error as exc:
                kind = "unavailable" if "UNAVAILABLE" in str(exc) else "auth_error"
                raise SourceError(kind, "login rejected") from None
            return self._read(box, window)
        except (OSError, imaplib.IMAP4.error) as exc:
            raise SourceError("unavailable", type(exc).__name__) from None
        finally:
            with contextlib.suppress(OSError, imaplib.IMAP4.error):
                box.logout()

    def _read(self, box: imaplib.IMAP4, window: Window) -> Fetched:
        folder = '"' + self.config["folder"].replace("\\", "\\\\").replace('"', '\\"') + '"'
        if box.select(folder, readonly=True)[0] != "OK":
            raise SourceError("invalid_response", "mail folder not found")
        since = window.start - timedelta(days=30)  # задание приходит раньше своего срока
        month = "Jan Feb Mar Apr May Jun Jul Aug Sep Oct Nov Dec".split()[since.month - 1]
        status, data = box.uid("search", None, "SINCE", f"{since.day}-{month}-{since.year}")
        if status != "OK":
            raise SourceError("invalid_response", "search failed")
        uids = (data[0] or b"").split()
        result = Fetched([])
        if len(uids) > MAX_MESSAGES:
            result.warnings.append(f"only the latest {MAX_MESSAGES} messages were read")
            result.unread.append(lambda old: (old.published or "") >= since.isoformat())
        for uid in uids[-MAX_MESSAGES:]:
            header = self._part(box, uid, "(BODY.PEEK[HEADER.FIELDS (FROM)])")
            if not self.allowed(parseaddr(str(header["from"] or ""))[1].lower()):
                continue
            message = self._part(box, uid, f"(BODY.PEEK[]<0.{MAX_MESSAGE_BYTES}>)")
            result.records.append(self._record(message, uid.decode()))
        return result

    @staticmethod
    def _part(box: imaplib.IMAP4, uid: bytes, what: str) -> email.message.EmailMessage:
        status, data = box.uid("fetch", uid, what)
        parts = [item[1] for item in data or [] if isinstance(item, tuple)]
        if status != "OK":
            raise SourceError("invalid_response", "fetch failed")
        return email.message_from_bytes(b"".join(parts), policy=email.policy.default)

    @staticmethod
    def _record(message: email.message.EmailMessage, uid: str) -> Record:
        subject = " ".join(str(message["subject"] or "").split()) or "(sans objet)"
        body = message.get_body(("plain", "html"))
        try:
            text = body.get_content() if body else ""
        except (LookupError, UnicodeError):
            text = ""
        if body and body.get_content_type() == "text/html":
            text = html_text(text)
        text = "\n".join(line.strip() for line in text.splitlines() if line.strip())[:MAX_TEXT]
        try:
            published = parsedate_to_datetime(str(message["date"])).astimezone(PARIS).date()
        except (TypeError, ValueError):
            published = datetime.now(PARIS).date()
        everything = f"{subject}\n{text}"
        kind: Kind = "message"
        if is_test(subject):
            kind = "test"
        elif HOMEWORK_WORDS.search(normalize(everything)):
            kind = "homework"
        names = tuple((p.get_filename() or "fichier", None) for p in message.iter_attachments())
        record = Record("mail", kind, subject, first_line(subject), text, attachments=names)
        return replace(
            record,
            key=fingerprint(str(message["message-id"] or uid)),
            due=find_due(everything, published),
            published=published.isoformat(),
        )


# --- настройка из окружения ---


def _group(env: Mapping[str, str], prefix: str, required: tuple, optional: dict) -> dict | None:
    """Переменные одного источника. Заполненные частично - ошибка запуска, а не тихий пропуск."""
    values = {name: env.get(f"{prefix}_{name}".upper(), "").strip() for name in required}
    if not any(values.values()):
        return None
    if missing := [f"{prefix}_{n}".upper() for n, v in values.items() if not v]:
        raise RuntimeError(f"incomplete {prefix} settings, missing: {missing}")
    extra = {n: env.get(f"{prefix}_{n}".upper(), "").strip() or d for n, d in optional.items()}
    return values | {k: v for k, v in extra.items() if v}


def _json(var: str, raw: str, required: set[str]) -> dict[str, str]:
    try:
        data = json.loads(raw)
    except ValueError:
        raise RuntimeError(f"{var}: not valid JSON") from None
    if not isinstance(data, dict) or not all(isinstance(data.get(k), str) for k in required):
        raise RuntimeError(f"{var}: must be a JSON object with {sorted(required)}")
    return data


def load_connectors(env: Mapping[str, str], state_dir: Path) -> list[Connector]:
    result: list[Connector] = []
    common = {"account": "student", "child": "", "pin": ""}
    token = env.get("PRONOTE_TOKEN", "").strip()
    if token:
        # Порядок постоянный: от строки ниже зависит отпечаток, который обязан пережить перезапуск.
        fields = ("pronote_url", "username", "password", "uuid", "client_identifier")
        data = _json("PRONOTE_TOKEN", token, set(fields))
        extra = {n: env.get(f"PRONOTE_{n.upper()}", "").strip() or d for n, d in common.items()}
        pronote = {"token": json.dumps({k: data[k] for k in fields}), "url": data["pronote_url"]}
        pronote |= {k: v for k, v in extra.items() if v}
    else:
        required = ("url", "username", "password")
        pronote = _group(env, "pronote", required, {"ent": "", **common})
    if pronote:
        if not pronote["url"].startswith("https://"):
            raise RuntimeError("PRONOTE_URL must start with https://")
        if pronote["account"] not in {"student", "parent"}:
            raise RuntimeError("PRONOTE_ACCOUNT must be 'student' or 'parent'")
        if ent := pronote.get("ent"):
            import pronotepy.ent

            if ent.startswith("_") or not callable(getattr(pronotepy.ent, ent, None)):
                raise RuntimeError("PRONOTE_ENT: unknown name, see pronotepy.ent")
        result.append(PronoteConnector(pronote, state_dir / "pronote_token.json"))
    if raw := env.get("CLASSROOM_OAUTH", "").strip():
        oauth = _json("CLASSROOM_OAUTH", raw, {"client_id", "client_secret", "refresh_token"})
        # Другой адрес нужен только тестам.
        base_url = env.get("CLASSROOM_BASE_URL") or "https://classroom.googleapis.com"
        result.append(ClassroomConnector(oauth, base_url))
    required = ("host", "user", "password", "senders")
    if imap := _group(env, "imap", required, {"port": "993", "folder": "INBOX"}):
        result.append(ImapConnector(imap))
    return result
