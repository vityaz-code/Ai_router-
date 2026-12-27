# ai-hub, этап 1

Каркас инфраструктуры с тремя изолированными отделами: coding, study, daily. Провайдеры пока заменены заглушкой, внешние API не вызываются.

```
клиент -> 127.0.0.1:8080 gateway -+- coding_net - router-coding - coding_data
          (токен -> отдел)        +- study_net  - router-study  - study_data
                                  +- daily_net  - router-daily  - daily_tmp - cleaner (без сети)
```

Router - один образ в трёх экземплярах. Общий экземпляр пришлось бы подключить ко всем сетям и volumes, и изоляции бы не было.

## Запуск

Нужны Docker и Compose v2.

```bash
cp .env.example .env && chmod 600 .env
for d in CODING STUDY DAILY; do
  sed -i "s/^GATEWAY_TOKEN_$d=.*/GATEWAY_TOKEN_$d=$(openssl rand -hex 32)/" .env
done
docker compose up -d --build --wait
```

Остановка: `docker compose down`. С флагом `-v` удалятся и данные отделов.

## Запрос

```bash
set -a; . ./.env; set +a
curl -s http://127.0.0.1:8080/v1/chat/completions \
  -H "Authorization: Bearer $GATEWAY_TOKEN_CODING" -H "X-Role: coding_primary" \
  -H "Content-Type: application/json" \
  -d '{"messages":[{"role":"user","content":"ping"}]}'
```

`X-Role` обязателен. Поле `model` игнорируется: провайдера выбирает роль. `stream: true` пока не поддерживается.

| Роль | Провайдер | Fallback | Отделы |
|---|---|---|---|
| `fact_check` | gemini | - | все |
| `coding_primary` | claude | openai-codex | coding |

| Код | Причина |
|---|---|
| 400 | нет `X-Role` или запрошен `stream` |
| 401 | нет токена или он неверный |
| 403 | `X-Department` не совпадает с токеном, либо роль недоступна отделу |
| 413 | тело больше 1 МБ |
| 422 | тело не соответствует контракту |
| 502, 504 | router отдела недоступен или не ответил вовремя |
| 503 | недоступны все провайдеры роли |

После правки `config/*.yaml`: `docker compose restart router-coding router-study router-daily`. Ошибка в конфиге не даст router запуститься.

## Проверка изоляции

```bash
# Токен study, запрос в coding: 403
curl -s -o /dev/null -w '%{http_code}\n' -X POST http://127.0.0.1:8080/v1/chat/completions \
  -H "Authorization: Bearer $GATEWAY_TOKEN_STUDY" -H "X-Department: coding"

# Из study не видно router-coding: ошибка разрешения имени
docker compose exec router-study python -c "import socket; socket.create_connection(('router-coding', 8000), 3)"

# У каждого router своя сеть и свои тома
docker inspect $(docker compose ps -q) --format \
  '{{.Name}} nets={{range $k,$_ := .NetworkSettings.Networks}}{{$k}} {{end}} vols={{range .Mounts}}{{.Name}}{{.Source}} {{end}}'

# Fallback claude -> openai-codex: повтори запрос выше, в ответе "model":"openai-codex"
STUB_FAIL_PROVIDERS=claude docker compose up -d --wait router-coding
docker compose up -d --wait router-coding   # вернуть как было
```

## Ограничения этапа 1

- `config/quotas.yaml` проверяется при старте, но расход ещё не считается и не ограничивается.
- Сети отделов `internal`, без интернета. Реальным адаптерам понадобится отдельный выход наружу.
- Изоляция действует между контейнерами. Пользователь самого VPS может обратиться к router по IP контейнера в обход gateway, поэтому shell-доступ к серверу выдавай только доверенным.
