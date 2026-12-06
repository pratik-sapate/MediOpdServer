# MediOPD Care Backend

This directory contains the Python FastAPI API and PostgreSQL setup for MediOPD Care.

The backend can be deployed independently from the Node.js frontend and is designed for a Docker deployment on [Render](https://render.com/) with a hosted PostgreSQL database.

## Run locally

Requirements: Python 3.10+ and PostgreSQL.

```bash
cd backend
python -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
cp .env.example .env
```

Update `DATABASE_URL` in `backend/.env`, initialize the database, and start the API:

```bash
python init_db.py
python app.py
```

The local API listens on `http://127.0.0.1:5000`.

## Environment variables

| Variable | Required | Description |
| --- | --- | --- |
| `DATABASE_URL` | Yes | PostgreSQL connection URL, for example `postgresql://user:password@host:5432/database?sslmode=require` |
| `DEMO_READ_ONLY` | No | Set to `true` to block patient, follow-up and appointment writes. |
| `FASTAPI_DEBUG` | No | Set to `true` to expose detailed API errors in debug mode. Use `false` in production. |
| `PORT` | Render supplies this | HTTP port used by the container. The Docker command defaults to `8000`. |

Do not commit `.env` or database passwords.

## Docker build

Build and run from the repository root:

```bash
cd backend
docker build -t mediopd-backend .
docker run --rm -p 8000:8000 \
  -e DATABASE_URL='postgresql://USER:PASSWORD@HOST:5432/DATABASE?sslmode=require' \
  -e DEMO_READ_ONLY=false \
  mediopd-backend
```

Or run from the repository root while selecting this Dockerfile:

```bash
docker build -f backend/Dockerfile -t mediopd-backend backend
docker run --rm -p 8000:8000 \
  -e DATABASE_URL='postgresql://USER:PASSWORD@HOST:5432/DATABASE?sslmode=require' \
  mediopd-backend
```

At startup the container runs `python init_db.py` to create missing tables and add the sample records, then starts Uvicorn.

Health check: `GET http://localhost:8000/api/health`

## Deploy separately on Render

1. Create a PostgreSQL database in Neon, Supabase, Render, or another managed provider.
2. Copy the complete PostgreSQL connection URL. Neon and some providers require `sslmode=require`.
3. Push this repository to GitHub.
4. In Render, choose **New → Web Service** and connect the repository.
5. Configure the service:
   - Runtime: **Docker**
   - Root Directory: `backend`
   - Dockerfile Path: `./Dockerfile`
   - Docker Context: `.`
   - Health Check Path: `/api/health`
6. Add these environment variables:
   - `DATABASE_URL`: your complete PostgreSQL connection URL
   - `DEMO_READ_ONLY`: `true` for a public read-only demo, or `false` for normal API writes
   - `FASTAPI_DEBUG`: `false`
7. Deploy the service.

Render supplies `PORT` automatically. The public service URL ends with an address such as `https://your-backend.onrender.com`.

Test the deployment:

```bash
curl https://your-backend.onrender.com/api/health
curl https://your-backend.onrender.com/api/dashboard
```

## API notes

- `GET /api/health` is the health endpoint.
- `GET /api/dashboard`, `/api/doctors`, `/api/availability`, `/api/patients`, `/api/follow-ups`, and patient history endpoints are read-only.
- `POST /api/patients`, `POST /api/appointments`, and follow-up create/update endpoints require write access.
- When `DEMO_READ_ONLY=true`, write requests return HTTP 403.

Do not point a public deployment at a real clinic database or enter real patient information.

## Frontend connection

Configure the separately deployed frontend or Node server with:

```text
PYTHON_API_URL=https://your-backend.onrender.com
```

The frontend does not need CORS changes because Node forwards browser API requests to FastAPI by default.

