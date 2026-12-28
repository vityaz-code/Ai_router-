# Отдел coding

- `dispatcher_prompt.md` - системный промпт отдела. После правки: `docker compose restart router-coding`.
- `diaries/_template.md` - шаблон дневника. Пять разделов обязательны, без них router не запустится.

Эта папка смонтирована в router-coding только для чтения. Рабочие данные живут в volumes, которые подключены только к нему:

| Volume | Путь | Что внутри |
|---|---|---|
| `coding_workspaces` | `/workspaces/<project>/` | файлы проектов |
| `coding_diaries` | `/diaries/<task-id>.md` | дневники задач |
| | `/diaries/<task-id>.result.json` | последний полный ответ: текст, файлы, итоги проверок |
| `coding_state` | `/state` | квота и cooldown |

## API

Все адреса принимают только токен coding, токены study и daily получают 403.

| Метод и путь | Назначение |
|---|---|
| `GET`, `POST /v1/coding/projects` | список, создание: `{"name"}` |
| `GET`, `POST /v1/coding/diaries` | список, создание: `{"project", "goal", "task_id"?}` |
| `GET /v1/coding/diaries/<task-id>` | дневник в Markdown |
| `POST /v1/coding/diaries/<task-id>/entries` | дозапись: `{"section": "done"\|"decisions"\|"next_step", "author", "text"}` |
| `POST /v1/coding/tasks` | запуск задачи |
| `GET /v1/coding/tasks/<task-id>` | `{"running", "result"}`: последний полный ответ, если связь оборвалась раньше |

Имена проектов и задач: латиница, цифры, `_` и `-`, до 64 символов. Раздел с фактами через API не дописывается: его ведёт только проверка через Gemini.

## Запуск задачи

```bash
set -a; . ./.env; set +a
hub() { curl -sS "http://127.0.0.1:8080/v1/coding/$1" \
  -H "Authorization: Bearer $GATEWAY_TOKEN_CODING" -H "Content-Type: application/json" "${@:2}"; }

hub projects -d '{"name":"project-a"}'

# Скопировать файлы проекта из текущей папки. Без .git: router к нему доступа не даёт.
tar c --exclude=.git -C ~/src/project-a . | docker compose exec -T router-coding tar x -C /workspaces/project-a

hub tasks -d '{"project":"project-a","task_id":"cache-1","goal":"Добавить кэш в app.py","files":["app.py"]}'
hub tasks -d '{"project":"project-a","task_id":"cache-1"}'   # продолжить со "Следующего шага"
```

| Поле | Значение |
|---|---|
| `project` | существующий проект |
| `task_id` | новый или существующий; без него создаётся автоматически |
| `goal` | обязательна для новой задачи, у существующей не меняется |
| `instructions` | что сделать в этом запуске; по умолчанию - «Следующий шаг» из дневника |
| `files` | файлы проекта для контекста, до 200 КБ в сумме |
| `execute` | `false` - только проверить зависимости и подготовить дневник |
| `apply` | `true` - записать изменённые файлы в проект; по умолчанию они только в поле `changes` |

Порядок работы:

1. Gemini ищет в задаче внешние библиотеки, API и версии и проверяет их. Шаг выполняется всегда.
2. Факты записываются в дневник.
3. Claude получает дневник и файлы. Если он недоступен, это отмечается в дневнике, и openai-codex получает его свежую версию.
4. Gemini проверяет ответ.
5. Сделанное, решения, следующий шаг и итог проверки записываются в дневник.

Если Gemini недоступен или кончилась квота на проверку, задача выполняется, но `[UNVERIFIED]` появляется в дневнике, в `answer`, в поле `verification` и в заголовке `X-Fact-Check: unverified`. Файлы не записываются, если ответ оборван, Gemini нашёл в нём ошибки или хотя бы один путь недопустим. Когда недоступны все исполнители, вернётся 503, а дневник сохранится: повтори запуск с тем же `task_id`.

Если клиент отключился, задача всё равно доводится до конца. Ответ сохраняется до отправки, и `GET /v1/coding/tasks/<task-id>` вернёт его вместе с файлами. Хранится только последний удачный ответ. Чтобы отличить свой запуск от предыдущего, передай в `POST` поле `run_id`: оно вернётся в `result`. Если файлы не записаны в проект (`apply` не задан или запись отменена), в дневнике будет строка «Не применено», а следующий исполнитель узнает, что этих файлов в проекте может не быть.

Router команд не выполняет: код и тесты он не запускает.

## Claude Code и Codex CLI

Указать хаб как адрес модели (`ANTHROPIC_BASE_URL` и аналоги) нельзя: Claude Code [требует](https://code.claude.com/docs/en/llm-gateway-protocol) `/v1/messages`, Codex - `/v1/responses`, а gateway отдаёт только `/v1/chat/completions` без инструментов. Поэтому CLI работают под своим входом, а с хабом связаны через дневник. Их расход в квоту 50/35/15 не входит.

Каждый запуск - отдельный контейнер, в который смонтирован только один проект. Токен отдела в контейнер не передаётся: с ним агент достал бы через API и другие проекты.

Нужны Docker 26+ и `jq`. Образ агента собирается один раз:

```bash
docker build -t ai-hub-agent - <<'EOF'
FROM node:22
RUN npm install -g @anthropic-ai/claude-code @openai/codex \
  && mkdir -p /home/agent /workspace && chown 10001:10001 /home/agent /workspace
ENV HOME=/home/agent
USER 10001:10001
WORKDIR /workspace
EOF

# agent ПРОЕКТ КОМАНДА... Домашняя папка с входом тоже своя у каждого проекта.
# volume-nocopy обязателен: иначе Docker отдаст пустую папку проекта пользователю root.
agent() { local project=$1; shift
  docker run --rm -i --cap-drop ALL --security-opt no-new-privileges --memory 2g \
    --mount "type=volume,src=ai-hub_coding_workspaces,dst=/workspace,volume-subpath=$project,volume-nocopy" \
    --mount "type=volume,src=ai-hub-agent-$project,dst=/home/agent" \
    -e CLAUDE_CODE_OAUTH_TOKEN -e CODEX_API_KEY ai-hub-agent "$@"; }
```

Вход: для Claude Code выполни `claude setup-token` на машине с браузером и экспортируй `CLAUDE_CODE_OAUTH_TOKEN`; для Codex экспортируй `CODEX_API_KEY` либо войди через `agent project-a codex login --device-auth`.

Работа над задачей:

```bash
# 1. Проверить зависимости и подготовить дневник
hub tasks -d '{"project":"project-a","task_id":"cache-2","goal":"Добавить кэш","execute":false}'

# 2. Передать дневник исполнителю
hub diaries/cache-2 | agent project-a claude -p "Выполни следующий шаг из дневника. В конце кратко опиши сделанное." \
  --allowedTools "Read,Edit,Write,Bash" | tee /tmp/result.txt

# 3. Записать результат
jq -Rs '{section:"done", author:"claude-code", text:.[0:4000]}' /tmp/result.txt | hub diaries/cache-2/entries -d @-
```

Если у Claude кончился лимит, повтори шаги 2 и 3 с Codex, он продолжит по тому же дневнику:

```bash
hub diaries/cache-2 | agent project-a codex exec --skip-git-repo-check \
  --dangerously-bypass-approvals-and-sandbox - | tee /tmp/result.txt
```

Этот флаг отключает внутреннюю песочницу Codex: границей служит контейнер. Используй его только так, не на самом VPS. `claude -p` выполняет хуки из `.claude/settings.json` проекта, поэтому чужие репозитории запускай с осторожностью.
