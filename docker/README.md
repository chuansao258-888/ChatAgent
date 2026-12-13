# ChatAgent Docker Infrastructure

All normal local services use the explicit Compose project name `chatagent`, so
Docker Desktop always shows them in one group. The project name does not depend
on the repository directory or the current shell directory.

Real local passwords and credentials live only in the ignored
`docs/env_variables.txt`. Spring and Compose YAML files contain variable names,
not secret values. Every Compose command below loads that one file explicitly.

Run commands from the repository root.

## Normal Local Stack

Start PostgreSQL, Redis, and RabbitMQ:

```powershell
docker compose --env-file docs/env_variables.txt -f docker/compose.yaml up -d
```

Start the core services plus Milvus, etcd, and MinIO in the same `chatagent`
group:

```powershell
docker compose --env-file docs/env_variables.txt -f docker/compose.yaml --profile vector up -d
```

Start only selected services when needed:

```powershell
docker compose --env-file docs/env_variables.txt -f docker/compose.yaml up -d postgres redis
```

Stop all normal services while preserving data:

```powershell
docker compose --env-file docs/env_variables.txt -f docker/compose.yaml --profile vector down
```

Do not add `--volumes` unless a complete local data reset is intentional.

## Load-Test Stack

The load-test services use the separate project name `chatagent-loadtest`, bound
to `127.0.0.1` only. The [Gatling harness](../chatagent/tools/gatling/README.md)
resolves each service by Compose project, service label, image and full container
id before a run.

### Ports (BP-01 adjustment)

| Service | Load-test host port | Container port | Normal stack host port |
| --- | --- | ---: | ---: |
| PostgreSQL | `127.0.0.1:15432` | `5432` | `127.0.0.1:5432` |
| Redis | `127.0.0.1:6379` | `6379` | `127.0.0.1:6379` |
| RabbitMQ | `127.0.0.1:5672`, `127.0.0.1:15672` | `5672`, `15672` | same |

Only PostgreSQL is remapped. The dedicated load-test instance publishes its
container port `5432` on the loopback host port `15432`; the normal
`chatagent` stack keeps `127.0.0.1:5432`, so a load-test backend can never
reach the daily database and the two Compose projects no longer compete for
host port `5432`. A capacity or resilience backend therefore targets
`jdbc:postgresql://127.0.0.1:15432/chatagent`.

Reconciliation, permit and queue observation does not depend on the host port:
those commands run inside the resolved load-test container
(`docker exec <full-container-id> psql -U app -d chatagent ...`, and the same
pattern for `redis-cli` and `rabbitmqctl`). Never address a container by name
and never reuse the normal stack's database for a load-test run.

The remapping does not license running both stacks together. The harness still
aborts while any container of the `chatagent` project is running, it never
stops a daily container, and the Compose file, the harness port guard and this
table must agree; a mismatch aborts the run instead of silently selecting a
database.

Start and stop, with the normal stack not running:

```powershell
docker compose --env-file docs/env_variables.txt -f docker/compose.load-test.yaml up -d
docker compose --env-file docs/env_variables.txt -f docker/compose.load-test.yaml down
```
