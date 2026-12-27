#!/usr/bin/env bash
# Полный стек в Docker с мок-провайдерами. Отдельный проект (ai-hub-test) и порт 18080:
# рабочий стек, его volumes и .env не затрагиваются. Ключи и интернет не нужны.
set -euo pipefail
cd "$(dirname "$0")/.."

for d in CODING STUDY DAILY; do export "GATEWAY_TOKEN_$d=$(openssl rand -hex 32)"; done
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

dc exec -T router-daily sh -c "touch -d '2 days ago' /data/tmp/old.txt; touch /data/tmp/new.txt"
check "cleaner удаляет старое" "removed file '/data/tmp/old.txt'" "$(dc exec -T cleaner python ttl_cleaner.py --once)"
check "cleaner не трогает свежее" '^new.txt$' "$(dc exec -T router-daily ls /data/tmp)"

if dc logs 2>&1 | grep -qE "mock-[aog][0-9]|$GATEWAY_TOKEN_CODING|$GATEWAY_TOKEN_STUDY|$GATEWAY_TOKEN_DAILY"; then
  echo "FAIL  секреты в логах"; FAILED=1
else echo "ok    секретов в логах нет"; fi
docker stats --no-stream --format '      {{.Name}} {{.MemUsage}}' $(dc ps -q)
exit $FAILED
