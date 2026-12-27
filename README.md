# MediOPD Care Backend

The API is implemented in Java with Spring Boot and PostgreSQL. It keeps the existing `/api/*` contract used by the Node.js frontend. The service initializes and seeds its PostgreSQL schema from `src/main/resources/schema.sql` on startup, including consultation rooms from doctors' current room numbers, two 10-bed general wards, six single-patient AC rooms and ten single-patient private non-AC rooms.

## Run locally

### Quick start (Docker Compose)

Requirements: Docker Engine and the Docker Compose plugin. From the repository root, run:

```bash
docker compose up --build
```

This starts PostgreSQL and the API, waits for the database to become healthy, and initializes/seeds the schema. PostgreSQL is published on host port `5433` by default to avoid colliding with a local PostgreSQL service on `5432`; set `POSTGRES_PORT` to choose another host port. Verify the API with `curl http://localhost:8000/api/health`. Stop the services with `Ctrl+C`, or run `docker compose down` in another terminal. Database data is kept in a named volume.

### Run with local Java/Maven

Requirements: Java 21+, Maven 3.9+, and a reachable PostgreSQL database. Set the connection details and start the service:

```bash
export DATABASE_URL='jdbc:postgresql://localhost:5433/DATABASE'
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
| `ADMIN_SESSION_VERIFY_URL` | No | Node session verification URL used to authorize administrator management requests. Defaults to `http://localhost:3000/auth/verify-session` for local development; the Render Blueprint sets the deployed frontend URL. |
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

This repository includes a `render.yaml` Blueprint and a multi-stage `Dockerfile`. Create a Render Blueprint from this repository and set the `DATABASE_URL` secret when prompted. The Java API verifies administrator sessions through the Node frontend, so no shared service token is needed. The Blueprint uses `/api/health` for health checks and runs with debug details disabled.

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
- `GET /api/admission-options` returns active admission rooms with free bed counts and active nurse/compounder options for the signed-in doctor.
- `GET /api/admissions`, `POST /api/admissions`, and `POST /api/admissions/{id}/discharge` list, create and discharge admissions for the linked doctor profile. A bed is assigned transactionally from the selected room's configured capacity.
- `/api/admin/authenticate` validates staff sign-in credentials. Other `/api/admin/*` routes require an administrator session supplied by the Node gateway and verified through `ADMIN_SESSION_VERIFY_URL`. They support doctor profile and optional doctor login management, receptionist/admin accounts, review history and admin activity.
- `GET /api/admin/performance` reports doctor patients with appointments and appointment totals, plus receptionist patient registrations and bookings for the last 30 days. Patient and appointment creator usernames are recorded on new writes through the Node gateway.
- `GET /api/admin/facilities`, `POST /api/admin/rooms`, `PATCH /api/admin/rooms/{id}`, `POST /api/admin/care-staff`, and `PATCH /api/admin/care-staff/{id}` configure consultation/admission room capacity and the active nurse/compounder roster.
- `GET/POST /api/admin/doctors/{id}/reviews` and `GET/POST /api/admin/staff/{id}/reviews` store dated reviews, 1–5 ratings, notes, reviewer usernames and next review dates. Review records remain attached when an account is soft-deleted.
- `DELETE /api/admin/doctors/{id}` soft-deletes a doctor profile and its linked sign-in. `DELETE /api/admin/staff/{id}` soft-deletes receptionist accounts and unlinked legacy doctor logins. Linked doctor access is managed from its doctor profile; records and review history remain in PostgreSQL.

The API retains the existing response field names, validation messages, booking reference format, and demo fee fields. API errors use the `{ "error": "..." }` shape consumed by the UI. Role-based write restrictions for doctor sessions are enforced by the Node frontend gateway.

The frontend Node service can continue forwarding requests to this backend with:

```text
PYTHON_API_URL=https://your-backend.onrender.com
```

For local development, the Java API uses the local Node session verifier by default. The Docker Compose configuration points the API container to `host.docker.internal:3000` so it can reach the frontend running on the host.

The setting name remains unchanged for compatibility with the existing frontend deployment.
