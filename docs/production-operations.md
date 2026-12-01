# Production deployment and operations

## Deployment baseline

The production container runs `SPRING_PROFILES_ACTIVE=production`. That profile disables the Spring Cloud
Config client and reads every environment-specific value from environment variables. Start from
[`.env.production.example`](../.env.production.example), copy it to `.env`, replace all placeholder secrets, and keep
that file out of source control. Inject secrets from the platform secret store instead of an `.env` file in managed
environments.

Required values:

| Variable | Purpose |
|---|---|
| `SPRING_DATASOURCE_PASSWORD` | PostgreSQL password |
| `REDIS_PASSWORD` | Redis password |
| `IDENTITY_ISSUER_URI` / `IDENTITY_AUDIENCE` | OIDC issuer and exact API audience; issuer validation is enforced |
| `IDENTITY_JWK_SET_URI` | Optional direct JWKS endpoint when discovery is unavailable |
| `LLM_API_KEY` | Chat-provider API key |
| `EMBEDDING_API_KEY` | Embedding-provider API key; still required as a non-empty value for keyless local Ollama |
| `LLM_BASE_URL` / `LLM_MODEL` | Explicit chat-provider endpoint and model |
| `EMBEDDING_BASE_URL` / `EMBEDDING_MODEL` | Explicit 768-dimension embedding endpoint and model |
| `SPRING_DATASOURCE_URL` | JDBC URL outside the bundled Compose network |
| `SPRING_DATASOURCE_USERNAME` | Database username outside the bundled Compose network |

Model servers are intentionally external to Compose. Their hostnames must resolve and be reachable from the
SemanticBase container. Provider endpoints/models and the database, Redis, HTTP, Tomcat, cache, timeout, Flyway,
and log settings have environment overrides documented by
[application-production.yml](../src/main/resources/application-production.yml). Do not publish `LLM_API_KEY`,
`EMBEDDING_API_KEY`, database credentials, or the `.env` file in logs or artifacts.

Build and start the local production-equivalent stack:

```bash
cp .env.production.example .env
docker compose config --quiet
docker compose up --build -d --wait
```

The application listens on `127.0.0.1:${APP_PORT:-8080}` in Compose. Put it behind an ingress that terminates TLS,
sets trusted client/proxy limits, applies authentication and authorization, and rate-limits ingestion and chat.
The app currently has no in-process public API authentication, so it must not be exposed directly to an untrusted
network.

The container runs as UID 10001 with a read-only root filesystem, dropped Linux capabilities, no privilege
escalation, a writable `tmpfs` at `/tmp`, and an init process. Compose CPU/memory limits are baselines, not capacity
measurements; tune them from production saturation, GC, database, and provider-latency telemetry.

## Health and actuator access

Management listens on port `8081`, separate from the application port `8080`. Only these actuator endpoints are
enabled: `/actuator/health`, `/actuator/info`, and `/actuator/prometheus`. Details are hidden, and the health probe
endpoints are:

- `/actuator/health/liveness` — JVM/process liveness
- `/actuator/health/readiness` — process and dependency readiness

Compose does not publish port 8081. Use these endpoints only from the platform's probe network and a private
monitoring plane; do not expose them through the public ingress. A platform deployment must route probes to port
8081 and traffic to port 8080. The bundled image health check probes readiness from inside the container.

The readiness endpoint includes health contributors such as PostgreSQL and Redis. Keep provider-facing requests out
of probes: a third-party outage should not make every replica restart, and should instead be covered by API metrics,
logs, alerts, and retries.

## Release gates

Before promoting an image:

1. `ci.yml` must pass unit/integration tests.
2. Trivy must pass the source/dependency and final-container HIGH/CRITICAL scans.
3. The production Compose smoke must pass readiness/liveness, public UI reachability, management-port isolation,
   and the non-root runtime assertion.
4. Run the scheduled or manual **RAG eval** against the intended model configuration. The workflow uses trusted
   `schedule`/`workflow_dispatch` events only and never receives provider secrets on PRs.
5. Verify the image digest, Flyway plan, migration compatibility, capacity, and rollback point in the target
   environment. Pin the exact digest in the deployment manifest.
6. Take and verify a fresh PostgreSQL backup before a release containing schema or destructive data changes.

Run the same image smoke locally with:

```bash
bash scripts/smoke-deployment.sh
```

## PostgreSQL backup and restore

SemanticBase's durable state is PostgreSQL: documents, chunks, metadata, and embeddings. Redis stores a regenerable
answer cache; do not treat it as a system of record. Provider requests and original uploads are not retained in
application storage.

Use managed point-in-time recovery when available. For a logical backup, run:

```bash
mkdir -p backups
docker compose exec -T postgres sh -c \
  'PGPASSWORD="$POSTGRES_PASSWORD" pg_dump -U semanticbase -d semanticbase --format=custom --no-owner --no-privileges' \
  > "backups/semanticbase-$(date -u +%Y%m%dT%H%M%SZ).dump"
```

Encrypt and copy the dump to independent storage; restrict access because it contains document text. Set a backup
schedule and retention period to the organization's recovery and compliance requirements. Regularly restore into an
isolated database and record the recovery point, elapsed time, schema version, and integrity checks.

For a restore, stop application writes, provision an empty target database, restore, then start one application
instance and let it pass readiness before restoring traffic:

```bash
docker compose stop semanticbase
docker compose exec -T postgres sh -c \
  'PGPASSWORD="$POSTGRES_PASSWORD" createdb -U semanticbase semanticbase_restore'
cat backups/restore-file.dump | docker compose exec -T postgres sh -c \
  'PGPASSWORD="$POSTGRES_PASSWORD" pg_restore -U semanticbase -d semanticbase_restore --no-owner --no-privileges'
```

Rename/promote the restored database according to the database platform, update a rollback-specific
`SPRING_DATASOURCE_URL`, run a single app instance, and verify `/actuator/health/readiness` plus representative
document and chat flows. Never automate `pg_restore --clean` against the live database.

## Data retention

There is no automatic document-deletion policy in v1. Define retention by tenant and legal requirement, and run
approved deletion jobs in a maintenance window. Inspect the PostgreSQL schema first and always take a backup.
Because chunks reference documents through JSON metadata, delete chunks before their parent documents:

```sql
BEGIN;

CREATE TEMP TABLE expired_documents ON COMMIT PRESERVE ROWS AS
SELECT id
FROM documents
WHERE tenant_id = :'tenant'
  AND created_at < :'cutoff';

SELECT count(*) AS expired_count FROM expired_documents;
-- Stop here and review expired_count and the tenant/cutoff scope.
```

If the scope is approved, run the deletes in the same `psql` session. Otherwise run `ROLLBACK`:

```sql
DELETE FROM chunks
WHERE metadata->>'document_id' IN (SELECT id::text FROM expired_documents);

DELETE FROM documents
WHERE id IN (SELECT id FROM expired_documents);

COMMIT;
VACUUM (ANALYZE) chunks;
VACUUM (ANALYZE) documents;
```

Supply quoted `psql` variables (`tenant` and `cutoff`) explicitly and keep both blocks in one interactive `psql`
session. Retention also needs separate controls for database backups, database logs, application logs, monitoring
data, and platform load-balancer/proxy logs. The semantic cache expires according to `CACHE_TTL`; Redis data is
disposable and can be purged during recovery. Changing embedding models requires deleting or re-ingesting old vectors
and purging the answer cache because vector spaces are not comparable.

## Migration and rollback

Flyway runs automatically at application startup and `validate-on-migrate` is required in production. Release
migrations use forward-only, backward-compatible expand/contract changes. Run at most one migration owner at a time.
After expansion is deployed, populate/backfill, then ship code that uses the new shape; only later remove old columns
or indexes in a separately approved migration.

Do not use `flyway:undo` or edit an applied migration. Check `flyway_schema_history` and application logs before
promotion. On normal application rollback:

1. Drain traffic and preserve the PostgreSQL backup.
2. Confirm the previous image predates no incompatible contract. It must be compatible with the current schema.
3. Deploy the previously verified image digest and wait for readiness plus smoke checks.
4. If the release included an irreversible/destructive migration, restore the database backup or use a documented
   compensating migration; never roll an older binary over an incompatible schema.

Keep the config-server path for local development only unless a managed config-server deployment and its
availability, authentication, encryption, and rollback policy have been separately approved.
