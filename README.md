# ai-hub, этап 8

Три изолированных отдела (coding, study, daily), роутинг в Claude, OpenAI и Gemini с ротацией аккаунтов, обязательный фактчекинг через Gemini, квоты и SSE. У coding есть изолированные проекты, дневники и запуск задач: [departments/coding/README.md](departments/coding/README.md). У study - предметы французской программы, синхронизация с PRONOTE, Classroom и почтой, адаптивное обучение и отдельный языковой трек (es, fr, en): [departments/study/README.md](departments/study/README.md). Для телефона есть Android-клиент: [mobile-app/README.md](mobile-app/README.md).

```
клиент -> 127.0.0.1:8080 gateway -+- coding_net - router-coding - coding_egress -> API провайдеров
          (токен -> отдел)        +- study_net  - router-study  - study_egress  -> API провайдеров
                                  +- daily_net  - router-daily  - daily_egress  -> API провайдеров
```

Router - один образ в трёх экземплярах, у каждого свои сети и volumes: `*_data` (у daily - `daily_tmp`, его чистит `cleaner`) и `*_state` (счётчики квоты, cooldown и ключи, введённые из приложения). Только у coding есть ещё `coding_workspaces` и `coding_diaries`.

## Запуск

Нужны Docker, Compose v2.24+ и около 700 МБ свободной памяти.

```bash
cp .env.example .env && chmod 600 .env
for name in GATEWAY_TOKEN_CODING GATEWAY_TOKEN_STUDY GATEWAY_TOKEN_DAILY ADMIN_TOKEN; do
  sed -i "s/^$name=.*/$name=$(openssl rand -hex 32)/" .env
done
docker compose up -d --build --wait
# аккаунты провайдеров впиши в .env до запуска или добавь потом из приложения
```

Обновление с этапа 1: сохрани свой `.env`, добавь в него аккаунты из `.env.example`, строки `PROVIDER_MODE` и `STUB_FAIL_PROVIDERS` удали. С этапа 2 или 3 достаточно `docker compose up -d --build --wait`; школьные источники study подключаются новыми строками из `.env.example`. Чтобы управлять подключениями с телефона, добавь в `.env` строку `ADMIN_TOKEN=` со значением из `openssl rand -hex 32`. Остановка: `docker compose down`; с флагом `-v` удалятся и данные отделов.

## Доступ с телефона

Gateway слушает только `127.0.0.1:8080`, наружу порт не открывается. Телефон подключается через VPN:

```bash
# Tailscale: gateway остаётся на 127.0.0.1
sudo tailscale serve --bg --tcp 8080 tcp://127.0.0.1:8080

# или WireGuard: адрес сервера внутри туннеля в .env, затем docker compose up -d gateway
GATEWAY_BIND=10.8.0.1
```

APK собирается так (нужны JDK 21 и Android SDK), результат в `mobile-app/dist/`:

```bash
cd mobile-app && ./setup-sdk.sh && ANDROID_HOME=~/android-sdk ./build-apk.sh
```

Подпись release, запуск после перезагрузки и хранение данных на телефоне: [mobile-app/README.md](mobile-app/README.md).

## Аккаунты

```
ANTHROPIC_ACCOUNTS=main=KEY1,backup=KEY2
```

Порядок - это приоритет. При 429 аккаунт отдыхает столько, сколько попросил провайдер (по умолчанию 60 с), при отказе ключа или нехватке денег - 10 минут, а запрос сразу уходит следующему аккаунту. Cooldown ведётся отдельно для каждой модели и переживает перезапуск. Если задать `CODING_ANTHROPIC_ACCOUNTS`, coding будет пользоваться только своими аккаунтами.

| Провайдер | Как подключить |
|---|---|
| Claude | API-ключ из Claude Console |
| OpenAI | API-ключ |
| Gemini | API-ключ или OAuth с refresh token (`GEMINI_OAUTH_ACCOUNTS`) |

### Управление из приложения

Ключи провайдеров и школьные входы можно менять без правки `.env` и без перезапуска: в приложении «Связь» → «Открыть подключения» или запросом. Всё это открывает только `ADMIN_TOKEN`. Токены отделов получают 403, а `ADMIN_TOKEN` не даёт доступа к отделам. Пустой `ADMIN_TOKEN` выключает управление.

| Метод и путь | Назначение |
|---|---|
| `GET /v1/admin/connections` | статусы всех подключений |
| `POST /v1/admin/providers/{anthropic,openai,gemini}` | `{"api_key"}`, для Gemini ещё `{"oauth": {"client_id","client_secret","refresh_token","quota_project_id"?}}` |
| `POST /v1/admin/providers/{...}/test` | проверить ключи: запрос сведений о модели, токены не тратятся |
| `POST /v1/admin/study/pronote` | `{"url","username","password","ent"?}` или `{"token"}`, плюс `account`, `child`, `pin` |
| `POST /v1/admin/study/classroom` | `{"client_id","client_secret","refresh_token"}` |
| `POST /v1/admin/study/imap` | `{"host","port"?,"user","password","senders","folder"?}` |
| `POST /v1/admin/study/{...}/test` | настоящий вход и чтение, задания не меняются |

```bash
admin() { curl -sS "http://127.0.0.1:8080/v1/admin/$1" -H "Authorization: Bearer $ADMIN_TOKEN" "${@:2}"; }
admin connections
read -rs KEY && printf '{"api_key":"%s"}' "$KEY" | admin providers/openai -d @-
admin providers/openai/test -X POST
```

Вход на сайте платформы есть только в приложении: Google возвращает refresh token сам (OAuth, PKCE), для Claude, OpenAI, Gemini и Gmail браузер открывает страницу, где ключ или пароль создают и копируют, а в PRONOTE входит сервер. На сервере для этого нет отдельных эндпоинтов: код OAuth он не видит и получает готовые данные через те же запросы. Способы и ограничения каждой платформы, в том числе 7 дней у Google в статусе Testing: [mobile-app/README.md](mobile-app/README.md#вход-на-сайте-платформы).

- Ответ содержит `configured`, `status`, `updated_at` и маску (`…9f3a`, `v…@gmail.com`). Самих секретов в нём нет, в тексте ошибок и в логах тоже.
- Статусы: `ok`, `unchecked` (ещё не проверяли), `auth_error`, `rate_limit`, `unavailable`, `invalid_response`, `not_configured`, `router_unavailable`.
- Ключ из приложения получают все три отдела, и он идёт раньше аккаунтов из `.env`, в том числе раньше `CODING_*`, `STUDY_*` и `DAILY_*`. У провайдера один такой ключ, у Gemini ещё и один OAuth; новый заменяет прежний. Аккаунты из `.env` остаются запасными.
- Школьный вход из приложения заменяет тот же источник из `.env` и хранится только в `study_state`.
- Каждая запись заменяет данные целиком, поэтому пароль вводится заново даже при смене адреса.
- Хранятся они в `/state/connections.json` с правами 600, в volume своего отдела, без шифрования, как и `.env`: ключ шифрования всё равно лежал бы рядом. Резервные копии volumes `*_state` береги так же, как `.env`.
- Удалить введённое из приложения: `docker compose exec router-study rm /state/connections.json` и `docker compose restart router-study`. Ключи провайдеров лежат ещё в `router-coding` и `router-daily`.

**Подписки.** OAuth-токены Claude Free/Pro/Max использовать в роутере нельзя: [правила Anthropic](https://code.claude.com/docs/en/legal-and-compliance) отводят их только для Claude Code и собственных приложений. Подписку можно использовать иначе: планы Max, Ultra и Team включают [ежемесячные кредиты на API](https://platform.claude.com/docs/en/about-claude/api-credits-for-subscribers), они привязываются к организации в Console, ключ которой и нужен здесь. Вход ChatGPT для OpenAI тоже не поддерживается: публичный API принимает ключи, и [оплачивается он отдельно](https://help.openai.com/en/articles/9039756-managing-billing-for-chatgpt-and-the-api-platform) от подписки.

## Роли

| Роль | Цепочка | Отдел | Фактчекинг |
|---|---|---|---|
| `fact_check` | gemini, без fallback | все | это он и есть |
| `coding_primary` | claude → openai-codex | coding | обязательный |
| `study_explain` | claude → openai → gemini | study | обязательный |
| `daily_fast` | openai-mini → gemini-flash → claude-haiku | daily | по заголовку `X-Fact-Check: true` |

Модели и цепочки меняются в `config/routing_tiers.yaml`. После правки `config/*.yaml`: `docker compose restart`. После правки `.env`: `docker compose up -d`. Ошибка в конфиге не даст router запуститься.

## Запрос

```bash
set -a; . ./.env; set +a
curl -sN http://127.0.0.1:8080/v1/chat/completions \
  -H "Authorization: Bearer $GATEWAY_TOKEN_CODING" -H "X-Role: coding_primary" \
  -H "Content-Type: application/json" \
  -d '{"stream":true,"messages":[{"role":"user","content":"ping"}]}'
```

`X-Role` обязателен. `model`, `temperature` и `top_p` принимаются, но игнорируются. `tools`, `response_format` и картинки не поддерживаются и отклоняются явно. В ответе `model` - имя маршрута, который ответил.

| Код | Причина |
|---|---|
| 400 | нет `X-Role`, неподдерживаемый параметр или запрос отклонили все провайдеры |
| 401 | нет токена или он неверный |
| 403 | `X-Department` не совпадает с токеном, роль недоступна отделу, либо `/v1/admin/*` с токеном отдела |
| 413, 422 | тело больше 1 МБ или не соответствует контракту |
| 429 | исчерпана квота отдела |
| 502, 504 | router отдела недоступен |
| 503 | недоступны все провайдеры роли; `Retry-After` - когда освободится ближайший аккаунт |

## Фактчекинг

Ответы `coding_primary` и `study_explain` router сам отправляет на проверку Gemini. Клиент отключить её не может. Результат - в поле `fact_check` (в SSE - в последнем чанке) и в заголовке `X-Fact-Check` (в SSE там `in-stream`: заголовки уходят раньше проверки).

| Статус | Значение | Что добавляется к тексту |
|---|---|---|
| `verified` | Gemini не нашёл ошибок или проверять нечего | ничего |
| `disputed` | найдены ошибки | `[ФАКТЧЕК: Gemini нашёл ошибки]` и список |
| `unverified` | проверка не состоялась | `[UNVERIFIED: фактчекинг недоступен]` |
| `unverified`, `inconclusive` или `incomplete` | Gemini не смог подтвердить или его ответ оборван | `[UNVERIFIED: Gemini не смог подтвердить ответ]` |
| `checked` | прямой вызов роли `fact_check`, вывод в тексте | ничего |
| `skipped` | не запрошена (daily) или ответ пустой | ничего |

Если Gemini недоступен или кончилась квота, прямой вызов `fact_check` вернёт HTTP 200 с маркером вместо текста. Это не 5xx намеренно: клиенты повторяют 5xx, и маркер потерялся бы.

## Streaming и fallback

Пока клиент не получил текст, отказ провайдера незаметен: отвечает следующий. Если провайдер оборвался посреди ответа, поток завершается событием `error` и `[DONE]`: склеивать начало одной модели с ответом другой router не станет. Без `stream` частичный ответ отбрасывается и отвечает следующий провайдер.

В потоке провайдер должен начать отвечать за 20 секунд, иначе запрос уходит следующему. У последнего в цепочке этого предела нет: заменить его некем. Если ответа ещё нет, router через 15 секунд всё равно открывает поток и шлёт `: keepalive`, поэтому ошибка после этого момента приходит событием `error`, а не кодом 503.

## Квоты

`config/quotas.yaml`: суточный бюджет в токенах (сутки по UTC) и доли 50/35/15. Считаются вход и выход всех провайдеров вместе с фактчекингом. Перед вызовом router резервирует худший случай (оценка входа + `max_output_tokens`), после - записывает фактический расход. Поэтому 429 может прийти чуть раньше полного исчерпания доли; помогает меньший `max_tokens`. Оценка входа приблизительная, и последний запрос может немного выйти за лимит.

`sublimits` ограничивает часть доли: у study на языки уходит не больше 40%, остальное всегда доступно школе.

`burst.enabled: true` разрешает занимать неиспользованное у других отделов, кроме `reserve_percent` их доли. Общий бюджет при этом не превышается, но отдел, у которого заняли, получит в этот день меньше своей доли.

```bash
curl -s http://127.0.0.1:8080/v1/quota -H "Authorization: Bearer $GATEWAY_TOKEN_CODING"
```

## Проверка

```bash
# Unit- и интеграционные тесты с моками, без ключей и Docker
python3 -m venv .venv && .venv/bin/pip install -q -r tests/requirements.txt
(cd tests && ../.venv/bin/python -m pytest -q)

# Весь стек в Docker с моками: изоляция сетей и volumes, 429, UNVERIFIED, квоты, SSE,
# проекты и дневники coding, синхронизация и обучение study, управление подключениями, cleaner. Нужен Docker 26+.
# Отдельный проект и порт 18080, рабочий стек и .env не затрагиваются.
./tests/e2e.sh

# Cleaner на рабочем стеке
docker compose exec router-daily touch -d '2 days ago' /data/tmp/old.txt
docker compose exec cleaner python ttl_cleaner.py --once
```

То же самое на каждый push запускает CI (`.github/workflows/mobile.yml`): `server` - весь pytest, `e2e` - `tests/e2e.sh`, `apk` - тесты приложения, сборка и контракт с сервером.

## Ограничения

- Изоляция действует между контейнерами. Пользователь самого VPS может обратиться к router по IP контейнера в обход gateway, поэтому shell-доступ к серверу выдавай только доверенным.
- Исходящий трафик router не ограничен списком хостов.
- Router не выполняет команды и не запускает тесты: реальные агенты работают в отдельных контейнерах, см. README отдела coding.
- PRONOTE читается неофициальным клиентом и может перестать работать после обновления сервера.
- Токен coding открывает все проекты отдела. Изолированы задачи друг от друга, а не владельцы токена.
- Выход разных моделей в квоте весит одинаково: учитываются токены, а не деньги.
