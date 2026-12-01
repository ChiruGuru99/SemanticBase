# SemanticBase

Chat with your team's documents: hybrid-retrieval RAG over a vector store you run, with a pluggable LLM provider.

A document intelligence platform that lets teams chat with their internal corpus (PDFs, wikis, technical docs, spreadsheets) using hybrid retrieval over a vector store you run.

Documents are ingested and stored on your own infrastructure. Embeddings and answers come from configurable model providers, which are hosted third-party services unless you point them at model servers you run (see [Data flow](#data-flow)).

## Stack

- Java 17, Spring Boot 3.4, Spring Security OAuth2 Resource Server, Spring AI 1.0, Spring Cloud Config 2024.0
- Postgres 17 + pgvector (HNSW index, 768-dim embeddings)
- Apache Tika 3 for PDF, Microsoft Office, OpenDocument, text/code, HTML, and XML ingestion
- Any OpenAI-compatible chat provider: Groq, Cloudflare Workers AI, NVIDIA NIM, Azure AI Foundry, or self-hosted vLLM
- Any OpenAI-compatible embedding provider with 768-dim output: Ollama (`nomic-embed-text`), Cloudflare Workers AI, OpenAI, Azure
- Memurai/Redis for semantic + exact-match answer cache
- Flyway, Testcontainers, Micrometer + Prometheus

## v1 scope

- Durable ingestion: Tika extraction, regex PII redaction, semantic chunking, leased PostgreSQL jobs, and transactional embedding into pgvector
- Hybrid retrieval: vector + lexical (`tsvector`) with Reciprocal Rank Fusion
- RAG chat with citations, streaming via SSE
- Two-tier answer cache (exact-match SHA + semantic cosine, tenant-scoped)
- Minimal browser UI at `/`
- JWT-authenticated API with claim-derived tenant isolation
- Public liveness health checks and authority-protected Prometheus metrics
- Abuse controls and provider failure isolation (request/upload limits, rate limits, timeouts, bounded
  concurrency, retry, and circuit breakers)
- Observability: Prometheus metrics for rate limits, uploads, Tika extraction, provider calls, retries,
  timeouts, concurrency, circuit state, and chat failures

Out of scope for v1: MCP tool integration, cross-encoder reranker (kept as a no-op interface), OCR.

## Launch protection defaults

Safe defaults are in `application.yml` and may be overridden through the config server:

- chat bodies: 16 KiB; queries: 8,000 characters
- multipart uploads: 25 MiB, with a 26 MiB request envelope
- upload extension, declared MIME type, and Tika-detected MIME type must agree; archives and other
  undeclared formats are rejected
- Tika: 1,000,000 extracted characters, 30 second wall timeout, bounded package/XML depth, rejected
  embedded documents, and a 100:1 maximum compression ratio; Office/OpenDocument ZIP containers are
  additionally capped at 100 MiB expanded and 10,000 entries
- tenant/user rate limits are Redis-backed, atomic fixed-window, per-minute limits for chat and ingestion
- chat/embedding provider calls have independent timeouts, concurrency caps, limited retries and
  circuit breakers; embedding writes are not retried after a possible partial side effect
- ingestion execution uses a bounded pool and queue

Clients receive explicit `400`/`413`/`415`, `429` with `Retry-After`, and `503`/`504` responses.
Streaming failures after an SSE response starts are delivered as a terminal `error` event rather than
a false `done` event. Rate-limit identity values are hashed in Redis; when Redis is unavailable,
protected endpoints fail closed with `503` rather than bypassing the shared limit.

## Prerequisites

- JDK 17 (JDK 21 recommended for production-safe virtual threads)
- Postgres 17 with the `pgvector` extension installed (default port 5432)
- Memurai or Redis 7 on `localhost:6379`
- An embedding provider (see [Embedding providers](#embedding-providers)). The config template uses Ollama locally:
  ```powershell
  ollama pull nomic-embed-text
  ```
- Spring Cloud Config Server running on `http://localhost:8888` (or set `CONFIG_SERVER_URL`)
- An OIDC/JWT issuer that publishes signing keys and issues access tokens for this API
- An API key for a chat provider (see [Chat providers](#chat-providers)); the config template uses Groq's free tier

For a production-equivalent local deployment, Docker/Compose can supply Postgres, Redis, and the app without a
config server. See [Production deployment and operations](docs/production-operations.md).

## Configuration model

Local development configuration is split between two locations:

- **`src/main/resources/application.yml`** — architectural config that's coupled to code or schema (vector dimension, model gates, Flyway, server port). Lives in this repo, rarely changes.
- **Spring Cloud Config Server** — environment-specific values and secrets (datasource, Redis, chat and embedding provider URL/key/model, cache thresholds). Templates in [deploy/config-server/](deploy/config-server/) — copy these into the git repo backing your config server.

The `production` profile is a separate self-contained environment contract in
[`application-production.yml`](src/main/resources/application-production.yml); it disables the config client.
Local/config-server startup is **fail-fast**: if the config server is unreachable on launch, the app refuses to
start. This avoids running a development profile with a half-configured context.

### Bootstrap sequence

1. Config server boots on `:8888` and serves YAML from its backing git repo.
2. SemanticBase starts, pulls `semanticbase.yml` + `semanticbase-{profile}.yml` from the server.
3. Local `application.yml` is merged with the fetched config; server values win on conflict.
4. Placeholders like `${SPRING_DATASOURCE_PASSWORD}` and `${LLM_API_KEY}` resolve from the SemanticBase JVM's env, **not** from the config repo (so secrets stay out of git).

## Quickstart

1. Create the database (one-time):
   ```sql
   CREATE DATABASE semanticbase;
   ```
2. Drop the templates from [deploy/config-server/](deploy/config-server/) into your config server's backing repo:
   - `semanticbase.yml`
   - `semanticbase-local.yml`
3. Verify your config server resolves the merged config:
   ```powershell
   curl.exe http://localhost:8888/semanticbase/local
   ```
4. Set the secrets as env vars on the SemanticBase host (PowerShell):
   ```powershell
   $env:IDENTITY_ISSUER_URI = "https://issuer.example"
   $env:IDENTITY_AUDIENCE = "semanticbase-api"
   $env:SPRING_DATASOURCE_PASSWORD = "postgres"
   $env:LLM_API_KEY = "..."
   $env:EMBEDDING_API_KEY = "..."   # any non-empty value for Ollama
   ```
5. Run:
   ```powershell
   .\mvnw.cmd spring-boot:run
   ```
6. Open the UI: http://localhost:8080
7. Health check: http://localhost:8080/actuator/health

## Production container quickstart

The `production` Spring profile is self-contained and environment-driven. It disables the config client, keeps
management on a separate internal port, and is paired with a non-root, read-only Compose deployment:

```bash
cp .env.production.example .env
# Replace every placeholder credential and provider key in .env.
docker compose config --quiet
docker compose up --build --detach --wait
bash scripts/smoke-deployment.sh
```

Only the application port is published on loopback. Put an authenticated/TLS-terminating ingress in front of it; do
not expose the app or actuator directly to the internet. The complete environment contract, release gates, backup,
restore, retention, migration, and rollback procedures are in
[docs/production-operations.md](docs/production-operations.md).

The supplied static UI is not an OAuth client. Direct browser API calls must therefore pass through an
authenticated reverse proxy/BFF that supplies the bearer token upstream, or the page must be embedded in an
identity-aware frontend. Do not disable resource-server security to make the UI reachable.

## Environment variables

| Env var | Default | Notes |
|---|---|---|
| `IDENTITY_ISSUER_URI` | *(required)* | OIDC issuer URI. Tokens must have the exact `iss` claim and valid signature/expiry. |
| `IDENTITY_AUDIENCE` | *(required)* | Exact audience this API accepts. |
| `IDENTITY_JWK_SET_URI` | OIDC discovery result | Optional direct JWKS endpoint. Set when metadata discovery is unavailable; issuer validation still applies. |
| `IDENTITY_TENANT_CLAIM` | `tenant_id` | JWT string claim used as the tenant ID. The token value is the sole tenant source for HTTP requests. |
| `IDENTITY_MONITORING_AUTHORITY` | `SCOPE_monitoring.read` | Granted authority required for `/actuator/**` except public health probes. |
| `SEMANTICBASE_SECURITY_ENABLED` | `true` | Emergency/test switch. Keep `true` in deployed environments. Test/eval profiles may disable it. |
| `SEMANTICBASE_DEVELOPMENT_TENANT` | `test` | Fixed tenant used only when security is disabled; never a production setting. |
| `CONFIG_SERVER_URL` | `http://localhost:8888` | Spring Cloud Config Server URL |
| `SPRING_PROFILES_ACTIVE` | `local` | Selects which `semanticbase-{profile}.yml` to overlay |
| `SPRING_DATASOURCE_PASSWORD` | *(required)* | Resolved by config server template |
| `LLM_API_KEY` | *(required)* | Chat provider API key; resolved by config server template |
| `EMBEDDING_API_KEY` | *(required)* | Embedding provider API key (any non-empty value for Ollama); resolved by config server template |
| `SERVER_PORT` | `8080` | |
| `SPRING_DATASOURCE_URL` | `jdbc:postgresql://postgres:5432/semanticbase` in production | Production database JDBC URL |
| `REDIS_HOST` / `REDIS_PASSWORD` | `redis` / *(required in production)* | Production Redis connection |
| `LLM_BASE_URL` / `LLM_MODEL` | *(required in production)* | Production chat endpoint and model |
| `EMBEDDING_BASE_URL` / `EMBEDDING_MODEL` | *(required in production)* | Production embedding endpoint and 768-dim model |
| `INGESTION_ENABLED` | `true` | Set to `false` only when another application instance handles the durable job queue |
| `INGESTION_POLL_INTERVAL` | `1s` | Poll frequency for ready durable jobs |
| `INGESTION_STARTUP_DELAY` | `0s` | Delay before scheduled polling begins; startup recovery still runs immediately |
| `INGESTION_JOBS_PER_POLL` | `10` | Maximum jobs drained per worker poll |
| `INGESTION_LEASE_DURATION` | `5m` | Maximum claim lease before a stalled job can be reclaimed |
| `INGESTION_MAX_ATTEMPTS` | `5` | Total attempts, including the first, before terminal `FAILED` |
| `INGESTION_RETRY_INITIAL_DELAY` | `2s` | Initial exponential backoff delay |
| `INGESTION_RETRY_MAX_DELAY` | `5m` | Maximum retry delay |
| `INGESTION_STAGED_BYTES_RETENTION` | `24h` | Retention for original upload bytes after `COMPLETED` or terminal `FAILED` |
| `INGESTION_MAX_STAGED_BYTES_PER_TENANT` | `1073741824` | Maximum staged bytes awaiting or actively processing per tenant |
| `INGESTION_CLEANUP_INTERVAL` | `1h` | Frequency for clearing expired terminal staged bytes |

All production overrides and capacity settings are declared in
[`application-production.yml`](src/main/resources/application-production.yml); required secrets deliberately
have no defaults. [`.env.production.example`](.env.production.example) is a template, not a secret store.

## Identity, authorization, and tenant isolation

SemanticBase is a stateless OAuth2 resource server. `/api/**` requires a bearer access token. The JWT must pass
signature, issuer, lifetime, and audience validation. The configured tenant claim must be a scalar, non-blank
string of at most 64 characters; missing, collection-valued, malformed, or oversized claims receive `403`.

The request body, multipart fields, query string, and path never select a tenant. This applies to document list/get,
ingestion, retrieval/chat, and cache purge. A document ID owned by another tenant returns `404`, and cache keys are
always written and purged under the claim-derived tenant. Retrieval's vector and lexical searches both receive that
same tenant value.

`GET /actuator/health`, `/actuator/health/liveness`, and `/actuator/health/readiness` return public status only.
Health details are disabled. Metrics, Prometheus, and all other Actuator endpoints require the configured monitoring
authority. For the default `SCOPE_monitoring.read`, configure the issuer to grant a `monitoring.read` scope to the
monitoring credential.

When running tests, `application-test.yml` disables the resource server so tests do not contact an identity provider
and assigns a fixed `test` tenant. Security-focused tests override that switch and use Spring Security's mocked JWT
authentication; the audience validator is tested independently. The manual eval workflow uses the same isolated
opt-out with an `eval` tenant. Security must remain enabled outside these controlled profiles.

## Durable ingestion

`POST /api/ingest` keeps its existing `202` / `200 duplicate` response behavior. New uploads and their original bytes are
inserted atomically into `documents` and the PostgreSQL `ingestion_jobs` table. Workers claim jobs with
`FOR UPDATE SKIP LOCKED`, a lease owner, and a lease expiry, so multiple application instances can cooperate without
an in-memory handoff. PENDING jobs and expired PROCESSING leases are recovered on startup; the lease duration is the
maximum delay before work abandoned by a crashed worker becomes eligible again.

Failures retry with bounded exponential backoff. `semanticbase.ingestion.max-attempts` limits total attempts; terminal
failures remain visible on `/api/documents` with the attempt count, last error, and completion time. Chunk replacement
is fenced by the current lease and runs as one transaction: existing chunks for that document and tenant are deleted,
all new batches are inserted, the tenant cache is invalidated, and only then is the job marked `COMPLETED`. A failure
rolls back the chunk transaction and cannot expose a partial document.
Cache keys carry a tenant generation captured before retrieval, so a response already in flight cannot repopulate
stale cache keys after an ingestion invalidation.

Pending upload bytes remain staged for recovery and are quota-limited per tenant. Staged bytes are
cleared immediately on `COMPLETED` or terminal `FAILED`; the retention setting only handles cleanup of
legacy terminal rows. Metadata and errors remain. Ingestion metrics are
exported under `semanticbase.ingestion.jobs`, `semanticbase.ingestion.queue`,
`semanticbase.ingestion.duration`, and `semanticbase.ingestion.attempts`.

## Chat providers

Chat goes through Spring AI's OpenAI client, so any OpenAI-compatible endpoint works. Set `spring.ai.openai.base-url` and
`spring.ai.openai.chat.options.model` in the config repo ([semanticbase.yml](deploy/config-server/semanticbase.yml), or a
profile override), and the provider's key in the `LLM_API_KEY` env var. No code change is needed to switch.
Free tiers change often; this table was checked on 2026-11-03.

| Provider | `model` | `base-url` | Cost | Notes |
|---|---|---|---|---|
| Groq (in the template) | `openai/gpt-oss-120b` | `https://api.groq.com/openai` | Free tier, no card | Llama 3.3 70B left Groq's free tier on 2026-08-16. Tight per-minute token limit; pace evals with `eval.delay-ms`. |
| Cloudflare Workers AI | `@cf/meta/llama-3.3-70b-instruct-fp8-fast` | `https://api.cloudflare.com/client/v4/accounts/<ACCOUNT_ID>/ai` | 10,000 Neurons/day free, no card | Roughly 75–150 RAG questions/day on the 70B. Key is a Workers AI API token. |
| NVIDIA NIM | `meta/llama-3.3-70b-instruct` | `https://integrate.api.nvidia.com` | Free developer credits | Key from build.nvidia.com. |
| Azure AI Foundry | your deployment name | `https://<resource>.openai.azure.com/openai` | Paid, covered by Azure free/student credits | Uses the v1 API; deploy e.g. Llama-3.3-70B-Instruct or gpt-oss-120b. |
| Self-hosted vLLM | served model name (`GET /v1/models`) | your server URL | Your GPU | The only option where queries and chunks never reach a third party. |

## Embedding providers

Embeddings use the same OpenAI-compatible client, configured separately so chat and embeddings can come from different
providers. Set `spring.ai.openai.embedding.base-url` and `spring.ai.openai.embedding.options.model` in the config repo,
and the key in `EMBEDDING_API_KEY`. Groq serves no embedding models.

The schema stores 768-dim vectors, so the model must output 768 dimensions. Vectors from different models are not
Comparable: after switching, re-ingest your documents and purge the current tenant's answer cache
(`DELETE /api/cache` with that tenant's bearer token).

| Provider | `model` | `base-url` | Cost | Notes |
|---|---|---|---|---|
| Ollama (in the template) | `nomic-embed-text` | `http://localhost:11434` | Free, runs on CPU | Ingested text stays on your machine. |
| Cloudflare Workers AI | `@cf/baai/bge-base-en-v1.5` | `https://api.cloudflare.com/client/v4/accounts/<ACCOUNT_ID>/ai` | Shares the 10,000 Neurons/day free allowance | 512-token input limit; chunks are up to 512 tokens, so long ones may be truncated. |
| OpenAI | `text-embedding-3-small` | `https://api.openai.com` | Paid | Also set `options.dimensions: 768`. |
| Azure AI Foundry | your `text-embedding-3-small` deployment | `https://<resource>.openai.azure.com/openai` | Covered by Azure credits | Also set `options.dimensions: 768`. |

## Evals

End-to-end RAG eval against a running instance (the configured embedding and chat providers). It ingests a small fictional
corpus ([src/test/resources/eval/corpus/](src/test/resources/eval/corpus/)) into an isolated `eval` tenant, asks the
questions in [questions.json](src/test/resources/eval/questions.json), and fails if any metric drops below its minimum:

- **hit@1 / MRR**: rank of the expected source document among the returned citations
- **fact recall**: expected facts present in the answer
- **abstention**: unanswerable questions get "I don't know"

Start the app, then:

```powershell
.\mvnw.cmd test -Peval
```

For an isolated manual eval, set `SEMANTICBASE_SECURITY_ENABLED=false` and
`SEMANTICBASE_DEVELOPMENT_TENANT=eval` before starting the app. The eval workflow sets these two values itself.
Never use this bypass for a shared or deployed instance; production eval calls must instead supply real bearer tokens.

Settings live in [eval.properties](src/test/resources/eval/eval.properties) (`eval.base-url`, `eval.delay-ms`); override one-off with
`-Deval.base-url=...` or `-Deval.delay-ms=10000` to stay under a free tier's per-minute token limit.
The set is ~26 questions, so one question moves a metric by ~4 points; don't read smaller deltas as signal.
The default `mvnw test` excludes evals; it runs the unit tests plus Testcontainers integration tests, which are skipped when Docker isn't available.

## CI

- **[ci.yml](.github/workflows/ci.yml)** runs on pushes and pull requests: build/tests, Trivy dependency/config/source
  scanning, a hardened final-image scan, and a production Compose smoke that verifies non-root execution, readiness,
  liveness, and actuator isolation. These jobs use no repository secrets, so they remain safe for fork PRs.
- **[eval.yml](.github/workflows/eval.yml)** is weekly and manual: Actions → *RAG eval* → *Run workflow*. It starts Postgres
  (pgvector), Redis and Ollama as service containers, loads [semanticbase.yml](deploy/config-server/semanticbase.yml)
  directly instead of a config server, starts the app and runs `-Peval`. Scores appear in the job log; the app log and
  reports are attached as the `eval-results` artifact. It has no `pull_request` trigger, so untrusted PRs never
  receive provider secrets.
  - Needs the `LLM_API_KEY` repository secret, plus `EMBEDDING_API_KEY` when the template uses a hosted embedding provider.
  - The `delay-ms` input paces questions for free-tier rate limits (default 15 s, ~7 minutes per run).

## Data flow

- **What stays local:** extraction (Tika), PII redaction and storage (Postgres, Redis) run on your infrastructure. Original files never leave it. Pending originals are staged in PostgreSQL until processing is complete or they reach the configured terminal retention.
- **What leaves:** with a hosted embedding provider, every redacted chunk is sent to it at ingestion, and each question at query time. With local Ollama, neither leaves. The chat provider receives the question and the top retrieved chunks (PII-redacted) at query time. With a hosted provider that text is processed on their infrastructure under their data policy; check whether a free tier trains on prompts before using real documents.
- For no third-party processing, use Ollama for embeddings and point `spring.ai.openai.base-url` at a vLLM server you control. Reaching it through a public tunnel such as ngrok still routes traffic through the tunnel provider.

## Development notes

- The pgvector dimension is fixed at 768. Moving to a model with a different output size requires a coordinated schema migration — keep this value in `application.yml`, not in the config server.
- The semantic cache threshold (`semanticbase.cache.semantic.threshold`) is tuned to 0.92 for `nomic-embed-text`; retune it when you switch embedding models (raise toward 0.97 for stronger ones).
