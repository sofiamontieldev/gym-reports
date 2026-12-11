# Gym Reports

Gym Reports turns training events into monthly workload reports for trainers. Gym CRM owns the agenda in MySQL and exposes the authenticated API. Reports receives changes and queries through ActiveMQ Classic and keeps its own projection in MongoDB.

## What it does

- Adds training minutes, subtracts cancellations, and keeps the trainer profile current. It handles duplicate deliveries and cancellations that arrive before the corresponding training.
- Checks operation and training IDs across trainers. Events that conflict with a stored identity go to the dead-letter queue.
- Returns minutes and hours by trainer, with optional year and month filters.
- Rebuilds the projection atomically from a CRM snapshot. An applied cutoff covers earlier events, and a retry of the same rebuild returns its original acknowledgement.
- Stores one summary per trainer in `gym_reports.trainings_duration_summary`. Trainer status is a BSON boolean and monthly minutes are 64-bit integers. The unique index `uk_trainer_username` covers `trainerUsername`, and the compound index `ix_trainer_name` covers `trainerFirstName` followed by `trainerLastName`.

[Event and deduplication contract](docs/contracts/trainer-workload-v2.md) · [Query contract](docs/contracts/reports-query.md) · [Rebuild contract](docs/contracts/reports-rebuild.md)

## Prerequisites

- For the full platform, use Docker with Linux containers and a Compose installation that supports `up --wait`. The platform runs MySQL 8.4, MongoDB 8.0 as a single-node replica set, and ActiveMQ Classic 6.2.0.
- Keep the corresponding Task NoSQL revisions of `gym-crm` and `gym-reports` in sibling directories. The CRM launcher prepares local credentials and ports. [Gym CRM repository](https://github.com/sofiamontieldev/gym-crm)
- To build or run Reports from source, use JDK 21. The included Maven Wrapper selects Maven 3.10.0. The application uses Spring Boot 3.4.0.

## Quick start with CRM

From the `gym-reports` root, switch to `gym-crm`. On Windows, the launcher creates `data/gym-postman-reports.env` on first use and starts two Reports replicas. The CRM health check should return `UP`.

```powershell
Set-Location ../gym-crm
powershell.exe -NoProfile -ExecutionPolicy RemoteSigned -File .\postman\Start-GymPostman.ps1
Invoke-RestMethod http://127.0.0.1:28082/actuator/health
```

For direct Compose usage, work from `gym-crm`. Copy `.env.example` to `.env` on first setup and fill in the MySQL, MongoDB, and ActiveMQ credentials listed in the template. Set `GYM_JWT_SECRET` to a Base64-encoded secret of at least 32 bytes. For the rebuild workflow, set `WORKLOAD_REBUILD_KEY` to a secret of at least 32 characters. Direct Compose publishes CRM on port `8080` by default. [CRM startup instructions](https://github.com/sofiamontieldev/gym-crm/blob/master/docs/GUIA-ARRANQUE.md) · [Environment template](https://github.com/sofiamontieldev/gym-crm/blob/master/.env.example)

```sh
docker compose up --build -d --wait --scale gym-reports=2 gym-crm
curl --fail http://127.0.0.1:8080/actuator/health
```

## Try a workload report

For the end-to-end regression, set `mode=reports` and `crm_base_url` to your CRM base URL in the Postman collection. Run folders `00 → 01 → 03 → 04 → 05B` in order. The total goes from **60 to 105 to 60 minutes** as the demo records two classes and deletes only the trainee with the 45-minute class. [Postman setup and Newman command](https://github.com/sofiamontieldev/gym-crm/blob/master/postman/pruebas-manuales-postman.md)

To query the API directly, sign in to CRM and use its access token. Supply the trainer username returned by CRM. This command queries October 2026, the month used in the Postman demo. Set the base URL to port `8080` if you used direct Compose. [Swagger UI with the Windows launcher](http://127.0.0.1:28082/swagger-ui/index.html) · [Swagger UI with direct Compose](http://127.0.0.1:8080/swagger-ui/index.html)

```powershell
$crmBaseUrl = 'http://127.0.0.1:28082'
$trainerUsername = Read-Host 'Trainer username'
$accessToken = Read-Host 'CRM access token'
Invoke-RestMethod -Uri "$crmBaseUrl/api/v1/reports/trainers/$trainerUsername/workload?year=2026&month=10" -Headers @{
    Authorization = "Bearer $accessToken"
}
```

Each period contains `trainingDuration` in minutes and `trainingHours` rounded to two decimals. A month filter requires a year. The first session appears after its event is processed. [Filters, response fields, and error codes](docs/contracts/reports-query.md)

## Run Reports independently

The default `dev` profile starts on port `8081` with MongoDB and ActiveMQ disabled. From the Reports root, run `.\mvnw.cmd spring-boot:run` on Windows or `sh ./mvnw spring-boot:run` on Linux or macOS. In a separate terminal, check that [Actuator health](http://127.0.0.1:8081/actuator/health) returns `UP`. The `dev` profile exposes Actuator and keeps the workload route disabled.

For a local standalone HTTP query against existing data, start Reports from its repository root with the `docker` profile and a reachable MongoDB replica set. Provide a complete URI for the database holding the summaries, including credentials, `authSource`, and the replica set name. With the Windows launcher defaults, the host port is `27030` and the database is `gym_reports`. A local connection to the single published member can use `replicaSet=rs0&directConnection=true`. Use an account with read and write access to that database and permission to create collections and indexes.

```powershell
# PowerShell 7
$env:SPRING_PROFILES_ACTIVE = 'docker'
$env:MONGODB_URI = Read-Host 'Full MongoDB connection URI' -MaskInput
$env:GYM_REPORTS_HTTP_ENABLED = 'true'
$env:GYM_INTEGRATIONS_ACTIVEMQ_ENABLED = 'false'
.\mvnw.cmd spring-boot:run
```

Use `GET /api/v1/reports/trainers/{trainerUsername}/workload` on port `8081` with the same year and month filters. This standalone HTTP API is unauthenticated and intended for local use. Compose disables the Reports business HTTP route and routes client requests through CRM.

## Build and test

Run from the Reports root. `clean verify` packages the Spring Boot JAR, runs unit tests and integration tests, and checks at least 80% unit-test line coverage. Integration tests start temporary MongoDB and ActiveMQ containers and use the sibling CRM checkout's broker configuration.

| Check | Windows PowerShell | Linux or macOS |
| --- | --- | --- |
| Unit tests and coverage report | `.\mvnw.cmd clean test jacoco:report` | `sh ./mvnw clean test jacoco:report` |
| Build, integration tests, and coverage gate | `.\mvnw.cmd clean verify` | `sh ./mvnw clean verify` |

The coverage report is at `target/site/jacoco/index.html`. Use the CRM Postman walkthrough above to verify the whole platform.

See the [Testing Guide](https://github.com/sofiamontieldev/gym-crm/blob/master/docs/testing.md) to run the Cucumber component tests for Reports with ActiveMQ and MongoDB or to test both services together.

## Operate and contribute

The integrated stack builds Reports using this repository's [Dockerfile](Dockerfile). Compose checks `/actuator/health` inside each Reports replica. On the Reports HTTP port, Actuator also exposes `/actuator/metrics` and `/actuator/prometheus`.

From the CRM root, inspect the logs for the default launcher project. For a direct Compose launch, use the same command without `--env-file` and `-p`.

```sh
docker compose --env-file data/gym-postman-reports.env -p gym-postman-reports logs --tail 100 gym-reports mongodb activemq
```

Use the internal `transactionId` to match CRM and Reports logs. Use the operations guide for snapshot recovery, queue permissions, and replaying a verified dead-letter message. Keep database and broker credentials in local configuration. [Messaging operations](https://github.com/sofiamontieldev/gym-crm/blob/master/docs/messaging-operations.md)

- `src/main/java/com/epam/gymreports/` contains the API, JMS listeners, domain model, and MongoDB access.
- `src/main/resources/` contains profile configuration.
- `src/test/` contains unit, component and integration tests. `docs/contracts/` defines message and response behavior.

When changing reporting behavior, update the relevant contract and tests together and run the full suite above.
