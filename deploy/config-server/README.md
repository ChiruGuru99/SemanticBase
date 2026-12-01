# Config Server templates

These files are **not** loaded by the SemanticBase application. They are templates you copy
into the git repo backing your Spring Cloud Config Server.

## How it wires together

1. Config server runs at `http://localhost:8888` (configurable via `CONFIG_SERVER_URL`).
2. The server reads YAML from a git repo (typical setup) keyed by application name + profile.
3. SemanticBase boots, sees `spring.config.import=configserver:...`, and pulls
   `semanticbase.yml` + `semanticbase-{activeProfile}.yml` from the server.
4. Architectural config in `application.yml` is merged with values from the server.
   Server values win on conflict.

## Files

- [semanticbase.yml](semanticbase.yml) — defaults applied to every profile
- [semanticbase-local.yml](semanticbase-local.yml) — overrides for the `local` profile

## Secrets

The templates reference `${SPRING_DATASOURCE_PASSWORD}` and `${LLM_API_KEY}` / `${EMBEDDING_API_KEY}` env vars
rather than embedding the values in the config repo. Identity issuer, audience, and optional JWKS settings
stay in the application's architectural `semanticbase.security` block and resolve from
`IDENTITY_ISSUER_URI`, `IDENTITY_AUDIENCE`, and `IDENTITY_JWK_SET_URI`. Spring resolves these placeholders
on the **client** side (the SemanticBase JVM), not on the config server, so the
config repo stays free of credentials.

Production startup fails if the issuer or audience is absent. Configure a scalar tenant claim (default:
`tenant_id`) in the issuer and grant the monitoring client the `monitoring.read` scope if the default authority
is retained. Never distribute identity secrets in this config; clients obtain access tokens from the issuer.

For production, replace env-var resolution with a Vault-backed config server profile
(`spring-cloud-starter-vault-config`) so secrets live in Vault and are fetched at startup.

## Smoke test

After dropping these files into your config repo and pointing the config server at it:

```powershell
curl.exe http://localhost:8888/semanticbase/local
```

Should return JSON with the merged config tree.

## Endpoint access

The API requires bearer JWTs. `/actuator/health`, liveness, and readiness are public status-only probes; all
other Actuator endpoints require the configured monitoring authority. A reverse proxy/BFF may terminate user
authentication and add the access token before forwarding to SemanticBase. Do not set
`SEMANTICBASE_SECURITY_ENABLED=false` for deployed environments.
