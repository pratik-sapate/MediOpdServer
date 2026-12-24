"""FastAPI API for the MediOPD Care dashboard."""

import os
import logging
from datetime import date
from pathlib import Path

from dotenv import load_dotenv
from fastapi import FastAPI, HTTPException, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse

from database import Database
from repository import ClinicRepository


load_dotenv(Path(__file__).with_name(".env"))


def create_app():
    """Build the app and connect its routes to the repository."""
    app = FastAPI(title="MediOPD Care API")
    app.debug = os.getenv("FASTAPI_DEBUG", os.getenv("FLASK_DEBUG", "false")).lower() == "true"
    read_only_demo = os.getenv("DEMO_READ_ONLY", "false").lower() == "true"
    clinic = ClinicRepository(Database())

    def require_write_access():
        """Stop public demo requests from changing the sample database."""
        if read_only_demo:
            raise HTTPException(
                status_code=403,
                detail="This public demo is read-only. Changes were not saved. Please do not enter real patient information.",
            )

    def validate_not_past_date(value, field_name, invalid_message):
        """Match the UI date fields by rejecting dates before today."""
        try:
            parsed_date = date.fromisoformat(value)
        except (TypeError, ValueError) as error:
            raise HTTPException(status_code=400, detail=invalid_message) from error

        if parsed_date < date.today():
            raise HTTPException(status_code=400, detail=f"{field_name} cannot be in the past.")

    @app.get("/")
    @app.head("/")
    def root():
        return {"message": "MediOPD Care API is running"}

    @app.get("/api/health")
    @app.head("/api/health")
    def health():
        return {"message": "Python API is ready"}

    @app.get("/api/dashboard")
    def dashboard():
        return clinic.get_dashboard()

    @app.get("/api/doctors")
    def doctors():
        return clinic.get_doctors()

    @app.get("/api/availability")
    def availability(department: str = "All", visit_date: str | None = None):
        if visit_date:
            try:
                date.fromisoformat(visit_date)
            except (TypeError, ValueError) as error:
                raise HTTPException(status_code=400, detail="Use a valid date.") from error
        return clinic.get_availability(department, visit_date)

    @app.get("/api/patients")
    def patients(search: str = ""):
        return clinic.get_patients(search)

    @app.post("/api/patients", status_code=201)
    def register_patient(details: dict | None = None):
        require_write_access()
        details = details or {}
        required_fields = ["name", "phone", "age", "gender"]
        if any(not str(details.get(field, "")).strip() for field in required_fields):
            raise HTTPException(
                status_code=400,
                detail="Please fill in the name, phone, age and gender.",
            )

        try:
            age = int(details["age"])
        except (TypeError, ValueError) as error:
            raise HTTPException(status_code=400, detail="Age must be a whole number.") from error

        if age < 0 or age > 130:
            raise HTTPException(status_code=400, detail="Enter an age between 0 and 130.")

        allowed_genders = {"Female", "Male", "Other", "Prefer not to say"}
        if details["gender"] not in allowed_genders:
            raise HTTPException(status_code=400, detail="Please choose a gender from the list.")

        details["age"] = age
        try:
            return clinic.register_patient(details)
        except ValueError as error:
            raise HTTPException(status_code=409, detail=str(error)) from error

    @app.get("/api/patients/{patient_id}/history")
    def patient_history(patient_id: int):
        history = clinic.get_patient_history(patient_id)
        if history is None:
            raise HTTPException(status_code=404, detail="Patient was not found.")
        return history

    @app.get("/api/follow-ups")
    def follow_ups():
        return clinic.get_follow_ups()

    @app.post("/api/follow-ups", status_code=201)
    def create_follow_up(details: dict | None = None):
        require_write_access()
        details = details or {}
        required_fields = ["patient_id", "doctor_id", "due_date", "due_time"]
        if any(not details.get(field) for field in required_fields):
            raise HTTPException(
                status_code=400,
                detail="Choose a patient, doctor, follow-up date and time.",
            )
        try:
            validate_not_past_date(details["due_date"], "Follow-up date", "Choose a valid follow-up date.")
            details["patient_id"] = int(details["patient_id"])
            details["doctor_id"] = int(details["doctor_id"])
            return clinic.create_follow_up(details)
        except ValueError as error:
            raise HTTPException(status_code=400, detail=str(error)) from error

    @app.put("/api/follow-ups/{follow_up_id}")
    def update_follow_up(follow_up_id: int, details: dict | None = None):
        require_write_access()
        details = details or {}
        required_fields = ["doctor_id", "due_date", "due_time"]
        if any(not details.get(field) for field in required_fields):
            raise HTTPException(
                status_code=400,
                detail="Choose a doctor, follow-up date and time.",
            )
        try:
            validate_not_past_date(details["due_date"], "Follow-up date", "Choose a valid follow-up date.")
            details["doctor_id"] = int(details["doctor_id"])
            follow_up = clinic.update_follow_up(follow_up_id, details)
            if follow_up is None:
                raise HTTPException(status_code=404, detail="Follow-up was not found.")
            return follow_up
        except ValueError as error:
            raise HTTPException(status_code=400, detail=str(error)) from error

    @app.post("/api/appointments", status_code=201)
    def book_appointment(details: dict | None = None):
        require_write_access()
        details = details or {}
        required_fields = ["patient_name", "phone", "doctor_id", "appointment_time"]
        missing_fields = [field for field in required_fields if not details.get(field)]
        if missing_fields:
            raise HTTPException(
                status_code=400,
                detail="Please fill in the patient name, phone, doctor and time.",
            )

        if details.get("appointment_date"):
            validate_not_past_date(
                details["appointment_date"],
                "Appointment date",
                "Choose a valid appointment date.",
            )

        allowed_modes = {"In-Person OPD", "Teleconsultation"}
        if details.get("mode", "In-Person OPD") not in allowed_modes:
            raise HTTPException(status_code=400, detail="Choose a valid appointment mode.")

        try:
            return clinic.book_appointment(details)
        except ValueError as error:
            raise HTTPException(status_code=400, detail=str(error)) from error
        except Exception as error:
            logging.exception("Could not book appointment")
            message = str(error) if app.debug else "Could not save the appointment. Please try again."
            raise HTTPException(status_code=500, detail=message) from error

    @app.exception_handler(HTTPException)
    async def http_exception_handler(request: Request, error: HTTPException):
        return JSONResponse(status_code=error.status_code, content={"error": error.detail})

    @app.exception_handler(RequestValidationError)
    async def request_validation_exception_handler(request: Request, error: RequestValidationError):
        messages = []
        for item in error.errors():
            location = ".".join(str(part) for part in item.get("loc", ()) if part != "body")
            message = item.get("msg", "Invalid value")
            messages.append(f"{location}: {message}" if location else message)
        return JSONResponse(
            status_code=422,
            content={"error": "; ".join(messages) or "Invalid request. Check the submitted values."},
        )

    @app.exception_handler(Exception)
    async def handle_error(request: Request, error: Exception):
        logging.exception("API request failed")
        message = str(error) if app.debug else "Something went wrong. Please try again."
        return JSONResponse(status_code=500, content={"error": message})

    return app


app = create_app()


if __name__ == "__main__":
    import uvicorn

    uvicorn.run(
        "app:app",
        host="127.0.0.1",
        port=5000,
        reload=os.getenv("FASTAPI_DEBUG", os.getenv("FLASK_DEBUG", "false")).lower() == "true",
    )
