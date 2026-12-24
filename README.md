# MediOPD Care Backend

The API is implemented in Java with Spring Boot and PostgreSQL. It keeps the existing `/api/*` contract used by the Node.js frontend. The service initializes and seeds its PostgreSQL schema from `src/main/resources/schema.sql` on startup.

## Run locally

Requirements: Java 21+, Maven 3.9+, and PostgreSQL.

Set a PostgreSQL connection URL and start the service:

```bash
export DATABASE_URL='postgresql://USER:PASSWORD@HOST:5432/DATABASE?sslmode=require'
mvn spring-boot:run
```

The service listens on `http://localhost:8000` by default. `DATABASE_URL` may also use the JDBC form `jdbc:postgresql://HOST:5432/DATABASE?sslmode=require`. When the URL contains user information, the service extracts it for the PostgreSQL JDBC driver. `DATABASE_USERNAME` and `DATABASE_PASSWORD` can be set separately when needed.

For local development, a simple `.env` file in the service directory is loaded when the process starts. Environment variables already set in the shell take precedence.

## Environment variables

| Variable | Required | Description |
| --- | --- | --- |
| `DATABASE_URL` | Yes | PostgreSQL URL. Render supplies the configured value to the service. |
| `DATABASE_USERNAME` | No | Optional database username override. |
| `DATABASE_PASSWORD` | No | Optional database password override. |
| `DEMO_READ_ONLY` | No | Set to `true` to reject patient, follow-up, and appointment writes. Defaults to `false`. |
| `FASTAPI_DEBUG` | No | Kept for compatibility; set to `true` to expose detailed API errors. Defaults to `false`. |
| `PORT` | No | HTTP port. Render supplies this automatically; local default is `8000`. |

Do not commit database credentials.

## Docker

Build and run from this repository root:

```bash
docker build -t mediopd-api .
docker run --rm -p 8000:8000 \
  -e DATABASE_URL='postgresql://USER:PASSWORD@HOST:5432/DATABASE?sslmode=require' \
  -e DEMO_READ_ONLY=false \
  mediopd-api
```

## Deploy on Render

This repository includes a `render.yaml` Blueprint and a multi-stage `Dockerfile`. Create a Render Blueprint from this repository and set the `DATABASE_URL` secret when prompted. The Blueprint uses `/api/health` for health checks and defaults to writable mode with debug details disabled. Set `DEMO_READ_ONLY=true` in Render for a read-only public demo.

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

The API retains the existing response field names, validation messages, write restrictions, booking reference format, and demo fee fields. API errors use the `{ "error": "..." }` shape consumed by the UI.

The frontend Node service can continue forwarding requests to this backend with:

```text
PYTHON_API_URL=https://your-backend.onrender.com
```

The setting name remains unchanged for compatibility with the existing frontend deployment.
