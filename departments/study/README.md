# Отдел study

Учёба по программе Франции. Ученику модели отвечают по-французски. Каждый предмет живёт в своих папках, материалы школы собираются из PRONOTE, Google Classroom и почты.

| Файл | Назначение |
|---|---|
| `config/study_subjects.yaml` | предметы, их алиасы и треки, класс ученика, порог низкой оценки |
| `skills/<предмет>/graph.yaml` | граф понятий и их prérequis |
| `dispatcher_prompt.md` | системный промпт |
| `diaries/_template.md` | шаблон дневника понятия |

После правки: `docker compose restart router-study`. Ошибка в этих файлах не даст router запуститься.

**Сначала укажи класс.** В `config/study_subjects.yaml` стоит `level: premiere`. Там же заполни `student.subjects`: тогда «LV2» однозначно станет, например, испанским.

Данные лежат в volume `study_data`, он подключён только к router-study:

```
/data/diaries/<предмет>/<понятие>.md     дневник
/data/materials/<предмет>/<задание>.md   задания из школы
/data/skills/<предмет>/mastery.json      карта мастерства
/data/quarantine/<id>.json               неоднозначные записи
/data/sync/state.json                    снимки источников и решения по карантину
```

## API

Только для токена study, coding и daily получают 403.

| Метод и путь | Назначение |
|---|---|
| `GET /v1/study/subjects` | предметы, понятия, мастерство |
| `POST /v1/study/sync` | опросить источники: `{"force"?}` |
| `GET /v1/study/sync` | задания, последние изменения и свежесть источников без опроса |
| `GET`, `POST /v1/study/quarantine` | список и решение |
| `POST /v1/study/step` | следующий шаг: `{"subject", "concept"?}` |
| `POST /v1/study/answer` | ответ ученика: `{"subject", "concept", "step_id", "answer"}` |
| `GET /v1/study/diaries/<предмет>/<понятие>` | дневник в Markdown |

```bash
set -a; . ./.env; set +a
study() { curl -sS "http://127.0.0.1:8080/v1/study/$1" \
  -H "Authorization: Bearer $GATEWAY_TOKEN_STUDY" -H "Content-Type: application/json" "${@:2}"; }

study sync -d '{}'
study step -d '{"subject":"maths"}'
study answer -d '{"subject":"maths","concept":"calcul_litteral","step_id":"ИЗ_ОТВЕТА","answer":"..."}'
```

## Подключение школы

Проще всего из приложения: «Связь» → «Открыть подключения» → «Школа», перезапуск не нужен. Другой способ - вписать значения в `.env` (`chmod 600`), затем `docker compose up -d`. Где взять значения, в обоих случаях одинаково. Вход из приложения заменяет тот же источник из `.env`. Незаполненный источник получает статус `not_configured`. Заполненный частично - ошибка запуска. Доступ везде только на чтение.

**PRONOTE.** Официального API для учеников нет, используется [pronotepy](https://github.com/bain3/pronotepy). Проверь, что школа это допускает. Варианты входа:

- Прямой: `STUDY_PRONOTE_URL` (адрес страницы, заканчивается на `eleve.html` или `parent.html`), `STUDY_PRONOTE_USERNAME`, `STUDY_PRONOTE_PASSWORD`.
- Через ENT региона: то же и `STUDY_PRONOTE_ENT` - имя функции из [списка pronotepy](https://pronotepy.readthedocs.io/en/stable/api/ent.html).
- По QR-коду, без хранения пароля: выполни команду ниже и вставь JSON в `STUDY_PRONOTE_TOKEN` одной строкой в одинарных кавычках. В приложении этот JSON вставляется в поле «Токен из QR». Токен одноразовый, router сам сохраняет следующий в `study_state`. Если удалить этот volume, понадобится новый QR.

```bash
docker compose run --rm --no-deps router-study python -m pronotepy.create_login
```

Для родительского аккаунта задай `STUDY_PRONOTE_ACCOUNT=parent` и `STUDY_PRONOTE_CHILD`.

**Google Classroom.**

1. В [Google Cloud Console](https://console.cloud.google.com/) создай проект, включи Classroom API и заведи OAuth client типа Web application с redirect URI `https://developers.google.com/oauthplayground`.
2. В [OAuth Playground](https://developers.google.com/oauthplayground) в настройках включи «Use your own OAuth credentials», впиши оба scope и войди аккаунтом ученика:
   `https://www.googleapis.com/auth/classroom.courses.readonly`
   `https://www.googleapis.com/auth/classroom.coursework.me.readonly`
3. Получи refresh token и запиши: `STUDY_CLASSROOM_OAUTH='{"client_id":"...","client_secret":"...","refresh_token":"..."}'`

Пока приложение в статусе Testing, Google отзывает refresh token через 7 дней: источник получит `auth_error`. Школьный администратор может запретить сторонние приложения, тогда вход не пройдёт.

**Почта.** `STUDY_IMAP_HOST`, `STUDY_IMAP_USER`, `STUDY_IMAP_PASSWORD` (для Gmail - пароль приложения) и обязательный список `STUDY_IMAP_SENDERS`. Письма остальных отправителей не читаются. Адрес отправителя можно подделать, поэтому почта - источник с самым низким приоритетом.

Регулярный опрос через cron на VPS, например каждые два часа с 6 до 22:

```
17 6-22/2 * * * cd /opt/ai-hub && . ./.env && curl -sS -o /dev/null http://127.0.0.1:8080/v1/study/sync -H "Authorization: Bearer $GATEWAY_TOKEN_STUDY" -H "Content-Type: application/json" -d '{}'
```

## Синхронизация

| Поле | Приоритет |
|---|---|
| срок, оценка | PRONOTE, Classroom, почта |
| текст, вложения | Classroom, PRONOTE, почта |

Дубли ищутся внутри одного предмета по номеру работы («DM n°3») или общим словам, если сроки расходятся не больше чем на 14 дней. Если источники называют разные сроки, это видно в `due_conflict`. Файлы не скачиваются, сохраняются названия и ссылки.

События: `new_homework`, `new_test`, `deadline_changed`, `low_grade`, `quarantined`. Низкая оценка ставит понятие, названное в заголовке контрольной, на перепроверку.

**Пусто или сбой.** У каждого источника есть `status`, `last_success_at`, `age_seconds` и `stale` (сбой или старше суток):

| `status` | Значение |
|---|---|
| `ok` | ответил, даже если записей 0 |
| `auth_error` | вход отклонён или токен протух |
| `unavailable` | не отвечает |
| `invalid_response` | ответил неожиданно |
| `never_synced`, `not_configured` | ещё не опрашивался, не подключён |

`no_new_tasks: true` бывает, только если ответили все источники. При любом сбое там `null`, а прежние задания остаются на месте. После `auth_error` вход с теми же данными повторяется не чаще раза в час, чтобы PRONOTE не заблокировал аккаунт; `{"force":true}` это обходит.

**Карантин**

| `reason` | Решение |
|---|---|
| `unknown_subject`, `ambiguous_subject`, `subject_not_followed` | `{"id","action":"assign","subject"}`; с `"remember":true` - и для всех следующих записей с таким названием |
| `ambiguous_duplicate` | `{"id","action":"merge","item_id"}` или `{"id","action":"separate"}` |
| `no_due_date` (письмо без ясного срока) | `{"id","action":"due","due":"2026-10-12"}` |
| `concept_unknown` (низкая оценка, тема неясна) | `{"id","action":"concept","concept"}` |

Любую запись можно убрать: `{"id","action":"discard"}`.

## Адаптивный цикл

1. Выбор понятия: сначала перепроверка, затем первое незакрытое. Если не закрыт prérequis, шаг будет по нему, даже когда запрошена другая тема.
2. Gemini сверяет понятие с действующей программой (Éduscol, BO).
3. Модель готовит объяснение и упражнение, Gemini проверяет их вместе с решением. Решение ученику не отдаётся.
4. Ответ оценивается по четырём измерениям: `terminologie`, `methode`, `transfert`, `redaction`. Gemini проверяет и оценку.

Мастерство понятия - худшее из четырёх измерений. Закрыто оно при 0.85 и двух проверенных ответах. Если Gemini недоступен, дневник и ответ получают `[UNVERIFIED]`, а измерение не поднимается выше 0.84. Если Gemini нашёл ошибку, статус будет `disputed`: мастерство не меняется.

**Мосты между предметами** записываются только так: `requires: ["maths:derivation >= 0.85"]`. Читается одно число из карты мастерства, дневники другого предмета не открываются. Пока мост закрыт, ответ - `blocked` со списком нужного.

Графы есть для maths, physique_chimie и francais. Это стартовый набор, а не полная программа: с текстом BO он построчно не сверен. Для нового предмета создай `skills/<предмет>/graph.yaml`, до этого `step` вернёт 404.
