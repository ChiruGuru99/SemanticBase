#!/usr/bin/env bash
set -euo pipefail

export SPRING_DATASOURCE_PASSWORD="${SPRING_DATASOURCE_PASSWORD:-smoke-only-postgres}"
export REDIS_PASSWORD="${REDIS_PASSWORD:-smoke-only-redis}"
export IDENTITY_ISSUER_URI="${IDENTITY_ISSUER_URI:-https://issuer.example}"
export IDENTITY_AUDIENCE="${IDENTITY_AUDIENCE:-semanticbase-smoke}"
export IDENTITY_JWK_SET_URI="${IDENTITY_JWK_SET_URI:-http://127.0.0.1:9/jwks}"
export LLM_BASE_URL="${LLM_BASE_URL:-http://127.0.0.1:9}"
export LLM_API_KEY="${LLM_API_KEY:-smoke-only-chat}"
export LLM_MODEL="${LLM_MODEL:-smoke-chat-model}"
export EMBEDDING_BASE_URL="${EMBEDDING_BASE_URL:-http://127.0.0.1:9}"
export EMBEDDING_API_KEY="${EMBEDDING_API_KEY:-smoke-only-embedding}"
export EMBEDDING_MODEL="${EMBEDDING_MODEL:-smoke-embedding-model}"

cleanup() {
  docker compose down --volumes --remove-orphans
}
trap cleanup EXIT

docker compose config --quiet
if [[ "${SKIP_BUILD:-0}" != "1" ]]; then
  docker compose build semanticbase
fi

if ! docker compose up --detach --wait; then
  docker compose ps
  docker compose logs --no-color
  exit 1
fi

app_user="$(docker compose exec -T semanticbase id -u | tr -d '\r')"
[[ "$app_user" != "0" ]] || {
  echo "SemanticBase container is running as root" >&2
  exit 1
}

curl --fail --silent --show-error --retry 10 --retry-delay 2 \
  http://127.0.0.1:${APP_PORT:-8080}/ > /dev/null

readiness="$(docker compose exec -T semanticbase \
  curl --fail --silent --show-error \
  http://127.0.0.1:8081/actuator/health/readiness)"
grep -q '"status":"UP"' <<< "$readiness"

liveness="$(docker compose exec -T semanticbase \
  curl --fail --silent --show-error \
  http://127.0.0.1:8081/actuator/health/liveness)"
grep -q '"status":"UP"' <<< "$liveness"

public_management_status="$(curl --silent --output /dev/null --write-out '%{http_code}' \
  http://127.0.0.1:${APP_PORT:-8080}/actuator/health)"
[[ "$public_management_status" == "404" ]] || {
  echo "Actuator is exposed on the application port (HTTP $public_management_status)" >&2
  exit 1
}

echo "Deployment smoke passed: app=${APP_PORT:-8080}, uid=$app_user, readiness=UP, liveness=UP"
