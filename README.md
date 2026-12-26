# MediOPD Care Backend

The API is implemented in Java with Spring Boot and PostgreSQL. It keeps the existing `/api/*` contract used by the Node.js frontend. The service initializes and seeds its PostgreSQL schema from `src/main/resources/schema.sql` on startup.

## Run locally

### Quick start (Docker Compose)

Requirements: Docker Engine and the Docker Compose plugin. From the repository root, run:

```bash
docker compose up --build
```

This starts PostgreSQL and the API, waits for the database to become healthy, and initializes/seeds the schema. Verify it with `curl http://localhost:8000/api/health`. Stop the services with `Ctrl+C`, or run `docker compose down` in another terminal. Database data is kept in a named volume.

### Run with local Java/Maven

Requirements: Java 21+, Maven 3.9+, and a reachable PostgreSQL database. Set the connection details and start the service:

```bash
export DATABASE_URL='jdbc:postgresql://localhost:5432/DATABASE'
export DATABASE_USERNAME='USER'
export DATABASE_PASSWORD='PASSWORD'
mvn spring-boot:run
```

The service listens on `http://localhost:8000` by default. `DATABASE_URL` may use a JDBC URL or a PostgreSQL URL such as `postgresql://USER:PASSWORD@HOST:5432/DATABASE?sslmode=require`. When the URL contains user information, the service extracts it for the PostgreSQL JDBC driver. `DATABASE_USERNAME` and `DATABASE_PASSWORD` can be set separately or used as overrides.

For local development, a simple `.env` file in the service directory is loaded when the process starts. Environment variables already set in the shell take precedence.

## Environment variables

| Variable | Required | Description |
| --- | --- | --- |
| `DATABASE_URL` | Yes | PostgreSQL URL. Render supplies the configured value to the service. |
| `DATABASE_USERNAME` | No | Optional database username override. |
| `DATABASE_PASSWORD` | No | Optional database password override. |
| `FASTAPI_DEBUG` | No | Kept for compatibility; set to `true` to expose detailed API errors. Defaults to `false`. |
| `ADMIN_SERVICE_TOKEN` | Yes for admin tools | Shared secret that must match the Node frontend service. It protects staff authentication and all administrator management routes. |
| `PORT` | No | HTTP port. Render supplies this automatically; local default is `8000`. |

Do not commit database credentials.

## Docker

Build and run from this repository root:

```bash
docker build -t mediopd-api .
docker run --rm -p 8000:8000 \
  -e DATABASE_URL='postgresql://USER:PASSWORD@HOST:5432/DATABASE?sslmode=require' \
  mediopd-api
```

## Deploy on Render

This repository includes a `render.yaml` Blueprint and a multi-stage `Dockerfile`. Create a Render Blueprint from this repository and set the `DATABASE_URL` and `ADMIN_SERVICE_TOKEN` secrets when prompted. Set the same `ADMIN_SERVICE_TOKEN` in the frontend Render service. The Blueprint uses `/api/health` for health checks and runs with debug details disabled.

The container listens on Render's `PORT` environment variable and falls back to port `8000` locally.

## API contract

- `GET /` and `GET /api/health` return their existing health messages. Both routes also support `HEAD`.
- `GET /api/dashboard`
- `GET /api/doctors`
- `GET /api/availability?department=All&visit_date=YYYY-MM-DD`
- `GET /api/patients?search=...`
- `POST /api/patients`
- `GET /api/patients/{patient_id}/history`
- `GET /api/follow-ups`
- `POST /api/follow-ups`
- `PUT /api/follow-ups/{follow_up_id}`
- `POST /api/appointments`
- `/api/admin/*` is reserved for the Node gateway and requires `X-Admin-Service-Key` to match `ADMIN_SERVICE_TOKEN`. It supports staff sign-in, doctor directory management, staff account management and admin activity history.

The API retains the existing response field names, validation messages, booking reference format, and demo fee fields. API errors use the `{ "error": "..." }` shape consumed by the UI. Role-based write restrictions for doctor sessions are enforced by the Node frontend gateway.

The frontend Node service can continue forwarding requests to this backend with:

```text
PYTHON_API_URL=https://your-backend.onrender.com
```

The setting name remains unchanged for compatibility with the existing frontend deployment.
