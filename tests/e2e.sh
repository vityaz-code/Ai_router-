#!/usr/bin/env bash
# Полный стек в Docker с мок-провайдерами. Отдельный проект (ai-hub-test) и порт 18080:
# рабочий стек, его volumes и .env не затрагиваются. Ключи и интернет не нужны.
set -euo pipefail
cd "$(dirname "$0")/.."

for d in CODING STUDY DAILY; do export "GATEWAY_TOKEN_$d=$(openssl rand -hex 32)"; done
export ADMIN_TOKEN=$(openssl rand -hex 32)
export ANTHROPIC_ACCOUNTS=main=mock-a1,backup=mock-a2
export OPENAI_ACCOUNTS=main=mock-o1 GEMINI_ACCOUNTS=main=mock-g1
URL=http://127.0.0.1:18080
FAILED=0

dc() { docker compose --env-file /dev/null -p ai-hub-test -f docker-compose.yml -f tests/compose.mock.yml "$@"; }
trap 'dc down -v >/dev/null 2>&1' EXIT

mock() {  # mock '{"modes": {"anthropic": "429"}}'
  dc exec -T mock python -c 'import sys, urllib.request as u
u.urlopen(u.Request("http://127.0.0.1:9000/_mock", sys.argv[1].encode(), {"Content-Type": "application/json"}))' "$1"
}
ask() {  # ask ОТДЕЛ РОЛЬ ТЕЛО [опции curl]
  local token="GATEWAY_TOKEN_${1^^}"
  curl -sN -i --max-time 60 "$URL/v1/chat/completions" -H "Authorization: Bearer ${!token}" \
    -H "X-Role: $2" -H "Content-Type: application/json" -d "$3" "${@:4}"
}
check() {  # check НАЗВАНИЕ ОБРАЗЕЦ ТЕКСТ
  if grep -qE -- "$2" <<<"$3"; then echo "ok    $1"; else echo "FAIL  $1: нет '$2' в: $3"; FAILED=1; fi
}

MSG='"messages":[{"role":"user","content":"ping"}]'

if [ "${1:-}" != --no-build ]; then dc build -q; fi
dc up -d --no-build --wait >/dev/null 2>&1

check "healthcheck" '"status":"ok"' "$(curl -s $URL/healthz)"
check "неверный токен: 401" '^401$' "$(curl -s -o /dev/null -w '%{http_code}' -X POST $URL/v1/chat/completions -H 'Authorization: Bearer wrong')"
check "чужой отдел: 403" 'HTTP/1.1 403' "$(ask study study_explain "{$MSG}" -H 'X-Department: coding')"

mock '{"modes": {"mock-a1": "429"}}'
check "429 -> второй аккаунт claude" '"model":"claude"' "$(ask coding coding_primary "{$MSG}")"
mock '{"modes": {"anthropic": "429"}}'
check "429 -> fallback openai-codex" '"model":"openai-codex"' "$(ask coding coding_primary "{$MSG}")"
check "429 -> fallback в SSE" '"model": "openai"' "$(ask study study_explain "{\"stream\":true,$MSG}")"

mock '{"modes": {"gemini": "500"}}'
check "Gemini недоступен: маркер" 'UNVERIFIED: фактчекинг недоступен' "$(ask daily fact_check "{$MSG}")"
check "Gemini недоступен: заголовок" 'x-fact-check: unverified' "$(ask daily fact_check "{$MSG}")"
check "Gemini недоступен: маркер в SSE" 'UNVERIFIED: фактчекинг недоступен' "$(ask coding coding_primary "{\"stream\":true,$MSG}")"

mock '{}'
check "SSE завершается [DONE]" 'data: \[DONE\]' "$(ask daily daily_fast "{\"stream\":true,$MSG}")"
for d in coding:50 study:35 daily:15; do
  token="GATEWAY_TOKEN_$(tr '[:lower:]' '[:upper:]' <<<"${d%:*}")"
  check "доля ${d%:*}: ${d#*:}%" "\"share_percent\":${d#*:}," \
    "$(curl -s $URL/v1/quota -H "Authorization: Bearer ${!token}")"
done
mock '{"tokens": 200000}'
CODES=$(for _ in 1 2 3; do ask daily daily_fast "{$MSG}" | head -1; done)
check "исчерпанная доля daily: 429" 'HTTP/1.1 429' "$CODES"
mock '{}'
check "study при этом работает" 'HTTP/1.1 200' "$(ask study study_explain "{$MSG}")"

CONNECT='import socket, sys; socket.create_connection((sys.argv[1], 8000), 3); print("CONNECTED")'
for ip in router-coding $(docker inspect "$(dc ps -q router-coding)" \
  --format '{{range .NetworkSettings.Networks}}{{.IPAddress}} {{end}}'); do
  OUT=$(dc exec -T router-study python -c "$CONNECT" "$ip" 2>&1 | tail -1 || true)
  if [ "$OUT" = CONNECTED ]; then echo "FAIL  study видит router-coding ($ip)"; FAILED=1; else echo "ok    study не видит router-coding ($ip)"; fi
done
SHARED=$(docker inspect $(dc ps -q router-coding router-study router-daily) \
  --format '{{range .Mounts}}{{if eq .Type "volume"}}{{.Name}}{{"\n"}}{{end}}{{end}}' | grep . | sort | uniq -d)
if [ -z "$SHARED" ]; then echo "ok    у отделов нет общих volumes"; else echo "FAIL  общие volumes: $SHARED"; FAILED=1; fi

coding() {  # coding ОТДЕЛ ПУТЬ [опции curl]
  local token="GATEWAY_TOKEN_${1^^}"
  curl -s -i --max-time 60 "$URL/v1/coding/$2" -H "Authorization: Bearer ${!token}" \
    -H "Content-Type: application/json" "${@:3}"
}
mock '{}'
check "study в /v1/coding: 403" 'HTTP/1.1 403' "$(coding study projects)"
check "daily в /v1/coding: 403" 'HTTP/1.1 403' "$(coding daily tasks -d '{"project":"project-a","goal":"x"}')"
for p in project-a project-b; do check "создан $p" 'HTTP/1.1 201' "$(coding coding projects -d "{\"name\":\"$p\"}")"; done
dc exec -T router-coding sh -c 'echo SECRET-B > /workspaces/project-b/secret.txt'
check "path traversal в project-b: 400" 'HTTP/1.1 400' \
  "$(coding coding tasks -d '{"project":"project-a","goal":"x","files":["../project-b/secret.txt"]}')"
# Предыдущие шаги отправили claude в cooldown, здесь он снова нужен.
dc exec -T router-coding python -c 'import sqlite3
sqlite3.connect("/state/router.sqlite3", autocommit=True).execute("DELETE FROM cooldowns")'
check "задача: Claude" '"provider":"claude"' \
  "$(coding coding tasks -d '{"project":"project-a","task_id":"t1","goal":"цель"}')"
mock '{"modes": {"anthropic": "429", "gemini": "500"}}'
check "задача: 429 -> openai-codex" '"provider":"openai-codex"' \
  "$(coding coding tasks -d '{"project":"project-a","task_id":"t1"}')"
DIARY=$(coding coding diaries/t1)
check "полный результат сохранён" '"running":false,"result":\{"task_id":"t1".*"provider":"openai-codex"' "$(coding coding tasks/t1)"
check "study в результат задачи: 403" 'HTTP/1.1 403' "$(coding study tasks/t1)"
check "дневник: оба исполнителя" 'claude недоступен \(rate_limit\), задачу принимает openai-codex' "$DIARY"
check "дневник: [UNVERIFIED]" '\[UNVERIFIED\] фактчекинг недоступен' "$DIARY"
MOUNTS=$(docker inspect $(dc ps -q) --format '{{.Name}} {{range .Mounts}}{{.Name}} {{end}}' | grep -E 'coding_(workspaces|diaries)')
if [ "$(wc -l <<<"$MOUNTS")" = 1 ] && grep -q router-coding <<<"$MOUNTS"; then
  echo "ok    проекты и дневники смонтированы только в router-coding"
else echo "FAIL  проекты и дневники видят: $MOUNTS"; FAILED=1; fi
# Так запускается внешний агент (departments/coding/README.md): ему виден один проект.
AGENT=$(docker run --rm --network none --entrypoint sh -w /workspace \
  --mount type=volume,src=ai-hub-test_coding_workspaces,dst=/workspace,volume-subpath=project-a,volume-nocopy \
  ai-hub/router:stage4 -c 'touch mine && ls; cat ../project-b/secret.txt /workspace/../project-b/secret.txt' 2>&1 || true)
check "агент пишет в свой проект" '^mine$' "$AGENT"
if grep -q SECRET-B <<<"$AGENT"; then echo "FAIL  агент читает project-b"; FAILED=1; else echo "ok    агент не видит project-b"; fi

study() {  # study ОТДЕЛ ПУТЬ [опции curl]
  local token="GATEWAY_TOKEN_${1^^}"
  curl -s -i --max-time 60 "$URL/v1/study/$2" -H "Authorization: Bearer ${!token}" \
    -H "Content-Type: application/json" "${@:3}"
}
mock '{}'
check "coding в /v1/study: 403" 'HTTP/1.1 403' "$(study coding subjects)"
check "daily в /v1/study: 403" 'HTTP/1.1 403' "$(study daily step -d '{"subject":"maths"}')"
check "Classroom пуст: ok" '"classroom":\{"status":"ok"' "$(study study sync -d '{}')"
mock '{"modes": {"classroom": "401"}}'
OUT=$(study study sync -d '{}')
check "Classroom отклонил токен: auth_error" '"classroom":\{"status":"auth_error"' "$OUT"
check "сбой не выдан за «нет новых задач»" '"no_new_tasks":null' "$OUT"
DUE=$(date -u -d '+5 days' '+{"year":%-Y,"month":%-m,"day":%-d}')
mock "{\"courses\": [{\"id\":\"1\",\"name\":\"Maths\"},{\"id\":\"2\",\"name\":\"LV2\"}], \"work\": {
  \"1\": [{\"id\":\"1\",\"title\":\"DM 1\",\"dueDate\":$DUE}], \"2\": [{\"id\":\"2\",\"title\":\"Texte\",\"dueDate\":$DUE}]}}"
OUT=$(study study sync -d '{"force":true}')
check "новая домашка по maths" '"type":"new_homework".*"subject":"maths"' "$OUT"
check "LV2 в карантине" '"reason":"ambiguous_subject"' "$(study study quarantine)"
mock '{"modes": {"gemini": "500"}, "answer": "<question>\nQ\n</question>\n<expected>\nE\n</expected>"}'
check "шаг без Gemini: [UNVERIFIED]" '"verification":"\[UNVERIFIED\]"' "$(study study step -d '{"subject":"maths"}')"
check "carnet: [UNVERIFIED]" '\[UNVERIFIED\] vérification indisponible' "$(study study diaries/maths/calcul_litteral)"
check "coding в readiness: 403" 'HTTP/1.1 403' "$(study coding readiness)"
check "daily в cours: 403" 'HTTP/1.1 403' "$(study daily cours)"
DAY=$(date -u '+%Y-%m-%dT00:00:00Z')
LESSONS="\"courses\": [{\"id\":\"1\",\"name\":\"Maths\"}], \"work\": {\"1\": [{\"id\":\"9\",\"title\":\"DS de maths\",\"dueDate\":$DUE}]},
  \"materials\": {\"1\": [{\"id\":\"1\",\"title\":\"Suites\",\"creationTime\":\"$DAY\"},{\"id\":\"2\",\"title\":\"Chapitre 4\",\"creationTime\":\"$DAY\"}]}"
mock "{$LESSONS}"
OUT=$(study study sync -d '{"force":true}')
check "le cours прочитан отдельно от заданий" '"cours":\{"status":"ok".*"review":1' "$OUT"
OUT=$(study study readiness)
check "готовность: цель 16, тема с урока, план" '"target":16.0.*"scope":"cours".*"concept":"suites".*"phase":"flaw_hunt"' "$OUT"
mock "{\"modes\": {\"materials\": \"403\"}, $LESSONS}"
OUT=$(study study sync -d '{"force":true}')
check "нет доступа к урокам: partial" '"classroom":\{"status":"partial"' "$OUT"
check "и «нет новых задач» не заявлено" '"no_new_tasks":null' "$OUT"
check "прежние уроки на месте" '"total":2' "$(study study cours)"
OUT=$(study study grades -d '{"subject":"maths","title":"DS suites","grade":12,"losses":{"redaction":4}}')
check "оценка 12/20 разобрана" '"losses":\{"redaction":4.0\},"basis":"teacher".*"points":12.0' "$OUT"
mock '{"modes": {"gemini": "500"}, "answer": "<question>\nQ\n</question>\n<expected>\nE\n</expected>"}'

check "контрольная без проверенных ответов закрыта" '"status":"locked"' "$(study study boss -d '{"subject":"maths"}')"
OUT=$(study study tree/maths)
check "карта: доступное и туман" '"state":"started"|"state":"open".*"fog":[1-9]' "$OUT"

check "coding в languages: 403" 'HTTP/1.1 403' "$(study coding languages)"
check "daily в languages: 403" 'HTTP/1.1 403' "$(study daily languages/step -d '{"language":"es"}')"
SCHOOL='find /data/skills /data/materials /data/quarantine /data/sync /data/diaries/maths -type f -exec sha256sum {} + | sort | sha256sum'
BEFORE=$(dc exec -T router-study sh -c "$SCHOOL")
OUT=$(study study languages/step -d '{"language":"es"}')
check "испанский без Gemini: [UNVERIFIED]" '"language":"es".*"verification":"\[UNVERIFIED\]"' "$OUT"
ITEM=$(grep -oP '"item":"\K[a-z_]+' <<<"$OUT" | head -1); STEP=$(grep -oP '"step_id":"\K[0-9a-f]{12}' <<<"$OUT")
mock '{"modes": {"gemini": "500"}, "answer": "<scores>\nexactitude: 0.4\nusage: 0.4\nproduction: 0.4\n</scores>\n<feedback>\nF\n</feedback>"}'
check "ответ по-испански: [UNVERIFIED]" '"status":"graded".*"verification":"\[UNVERIFIED\]"' \
  "$(study study languages/answer -d "{\"language\":\"es\",\"item\":\"$ITEM\",\"step_id\":\"$STEP\",\"answer\":\"Quiero\",\"latency_ms\":1000}")"
check "дневник и повторения языка отдельно" "^lang_es/$ITEM.md lang_es.json$" \
  "$(dc exec -T router-study sh -c 'cd /data/diaries && echo $(ls lang_es/*.md) $(ls ../srs)')"
check "daily в ленту языков: 403" 'HTTP/1.1 403' "$(study daily languages/feed/es)"
mock '{"modes": {"gemini": "500"}, "answer": "<frames>\nbuild | Quiero agua | agua | a\nbuild | Quiero té | té | b\nbuild | Quiero pan | pan | c\n</frames>"}'
check "объяснение без Gemini: [UNVERIFIED]" '"status":"animation".*"verification":"\[UNVERIFIED\]"' \
  "$(study study languages/feed/animation -d '{"language":"es"}')"
check "лента: объяснение есть, TikTok выключен" '"type":"animation_spec".*"tiktok":\{"status":"disabled"' "$(study study languages/feed/es)"
check "у карточки есть навык" '"skill_id":"es\.[a-z_]+","target_tier":[1-5]' "$(study study languages/feed/es)"
check "лента пробелов: вид пробела у карточки" '"gap":"(unverified_only|fragile)"' "$(study study languages/feed/es/gaps)"
check "вуз выбран, требования не сверены" '"selected":"epfl_bachelor".*"verification":"\[UNVERIFIED\]","reason":"not_checked"' \
  "$(study study portrait/target -d '{"target":"epfl_bachelor"}')"
check "портрет: непроверенный испанский" '"language":"es".*"gap":"unverified_only"' "$(study study portrait)"
check "daily к портрету: 403" 'HTTP/1.1 403' "$(study daily portrait)"
check "coding к портрету: 403" 'HTTP/1.1 403' "$(study coding portrait/target -d '{"target":null}')"
check "coding к навыкам: 403" 'HTTP/1.1 403' "$(study coding languages)"
if [ "$BEFORE" = "$(dc exec -T router-study sh -c "$SCHOOL")" ]; then
  echo "ok    язык не изменил школьные данные"; else echo "FAIL  язык изменил школьные данные"; FAILED=1; fi
check "расход языка учтён в под-лимите" '"quota":\{"limit":140000,"used":[1-9]' "$(study study languages)"

mock '{"answer": "<question>\nQ\n</question>\n<expected>\nE\n</expected>\n<scores>\nmethode: 0.9\ncalcul_litteral: 0.9\nprobabilites: 0.8\n</scores>\n<feedback>\nF\n</feedback>"}'
for c in calcul_litteral probabilites; do
  STEP=$(study study step -d "{\"subject\":\"maths\",\"concept\":\"$c\"}" | grep -oP '"step_id":"\K[0-9a-f]{12}')
  check "maths/$c: ответ проверен" '"verification":"verified"' \
    "$(study study answer -d "{\"subject\":\"maths\",\"concept\":\"$c\",\"step_id\":\"$STEP\",\"answer\":\"R\",\"latency_ms\":1000}")"
done
check "телеметрия: ответы и веса форматов" '"streak_days":1.*"maths":\{"proof_first":.*"latency_ms":[0-9]' "$(study study telemetry)"
BOSS=$(study study boss -d '{"subject":"maths"}' | grep -oP '"boss_id":"\K[0-9a-f]{12}')
check "контрольная сдана: 17/20" '"points":17.0.*"defeated":true' \
  "$(study study boss/answer -d "{\"subject\":\"maths\",\"boss_id\":\"$BOSS\",\"answer\":\"R\"}")"
MOUNTS=$(docker inspect $(dc ps -q) --format '{{.Name}} {{range .Mounts}}{{.Name}} {{end}}' | grep -E 'study_(data|state)')
if [ "$(wc -l <<<"$MOUNTS")" = 1 ] && grep -q router-study <<<"$MOUNTS"; then
  echo "ok    volumes study смонтированы только в router-study"
else echo "FAIL  volumes study видят: $MOUNTS"; FAILED=1; fi

admin() {  # admin ТОКЕН ПУТЬ [опции curl]
  curl -s -i --max-time 120 "$URL/v1/admin/$2" -H "Authorization: Bearer $1" "${@:3}"
}
mock '{"modes": {"anthropic": "401", "mock-a9-from-the-phone": "ok"}}'
for d in CODING STUDY DAILY; do
  token="GATEWAY_TOKEN_$d"
  check "токен $d в /v1/admin: 403" 'HTTP/1.1 403' "$(admin "${!token}" connections)"
  check "токен $d не меняет ключи: 403" 'HTTP/1.1 403' "$(admin "${!token}" providers/openai -d '{"api_key":"mock-o9-foreign"}')"
done
check "ADMIN_TOKEN не открывает отдел: 401" 'HTTP/1.1 401' "$(curl -s -i $URL/v1/coding/projects -H "Authorization: Bearer $ADMIN_TOKEN")"
STARTED=$(docker inspect $(dc ps -q) --format '{{.State.StartedAt}}')
check "новый ключ Claude сохранён" '"source":"app"' "$(admin "$ADMIN_TOKEN" providers/anthropic -d '{"api_key":"mock-a9-from-the-phone"}')"
check "ключ проверен" '"status":"ok"' "$(admin "$ADMIN_TOKEN" providers/anthropic/test -X POST)"
check "ключ работает без перезапуска" '"model":"claude"' "$(ask coding coding_primary "{$MSG}")"
admin "$ADMIN_TOKEN" study/imap -d '{"host":"mock","user":"u@x.fr","password":"mock-o9-imap","senders":"@x.fr"}' >/dev/null
check "почта без TLS-сервера: unavailable" '"status":"unavailable"' "$(admin "$ADMIN_TOKEN" study/imap/test -X POST)"
OUT=$(admin "$ADMIN_TOKEN" connections)
check "статусы подключений" '"imap":\{"configured":true' "$OUT"
if grep -qE 'mock-[acog][0-9]' <<<"$OUT"; then echo "FAIL  секрет в ответе /v1/admin"; FAILED=1; else echo "ok    секретов в ответе нет"; fi
if [ "$STARTED" = "$(docker inspect $(dc ps -q) --format '{{.State.StartedAt}}')" ]; then
  echo "ok    контейнеры не перезапускались"; else echo "FAIL  контейнеры перезапущены"; FAILED=1; fi
check "школьный пароль в study, права 600" '^600 1$' \
  "$(dc exec -T router-study sh -c 'echo $(stat -c %a /state/connections.json) $(grep -c mock-o9-imap /state/connections.json)')"
for d in coding daily; do
  check "в $d его нет" '^0$' "$(dc exec -T router-$d sh -c 'cat /state/* | grep -c mock-o9-imap || true')"
done
check "ADMIN_TOKEN есть только у gateway" '^gateway $' \
  "$(for s in gateway router-coding router-study router-daily; do dc exec -T $s env | grep -q '^ADMIN_TOKEN=' && printf '%s ' $s; done; echo)"

dc exec -T router-daily sh -c "touch -d '2 days ago' /data/tmp/old.txt; touch /data/tmp/new.txt"
check "cleaner удаляет старое" "removed file '/data/tmp/old.txt'" "$(dc exec -T cleaner python ttl_cleaner.py --once)"
check "cleaner не трогает свежее" '^new.txt$' "$(dc exec -T router-daily ls /data/tmp)"

if dc logs 2>&1 | grep -qE "mock-[acog][0-9]|$GATEWAY_TOKEN_CODING|$GATEWAY_TOKEN_STUDY|$GATEWAY_TOKEN_DAILY|$ADMIN_TOKEN"; then
  echo "FAIL  секреты в логах"; FAILED=1
else echo "ok    секретов в логах нет"; fi
docker stats --no-stream --format '      {{.Name}} {{.MemUsage}}' $(dc ps -q)
exit $FAILED
