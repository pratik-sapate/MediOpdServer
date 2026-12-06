"""Database queries used by the dashboard and its forms."""


class ClinicRepository:
    """Keeps SQL queries in one place so route code stays easy to read."""

    def __init__(self, database):
        self.database = database

    def get_dashboard(self):
        with self.database.connection() as connection:
            stats = connection.execute(
                """
                SELECT
                    (SELECT COUNT(*) FROM appointments
                     WHERE visit_date = CURRENT_DATE) AS opd_count,
                    (SELECT COUNT(*) FROM appointments
                     WHERE visit_date = CURRENT_DATE AND status = 'Waiting') AS waiting_count,
                    (SELECT COUNT(*) FROM follow_ups
                     WHERE due_date = CURRENT_DATE AND add_alert = TRUE) AS follow_ups_due,
                    (SELECT COUNT(*) FROM doctors WHERE is_available) AS doctors_available,
                    (SELECT COUNT(*) FROM doctors) AS doctors_total
                """
            ).fetchone()

            queue = connection.execute(
                """
                SELECT a.id, a.token_number, p.name AS patient_name,
                       d.name AS doctor_name, d.specialty, a.appointment_time,
                       a.status, p.id AS patient_id
                FROM appointments a
                JOIN patients p ON p.id = a.patient_id
                JOIN doctors d ON d.id = a.doctor_id
                WHERE a.visit_date = CURRENT_DATE
                ORDER BY a.appointment_time, a.token_number
                """
            ).fetchall()

            follow_up = connection.execute(
                """
                SELECT f.id, p.name AS patient_name, p.id AS patient_id,
                       f.due_time, d.name AS doctor_name
                FROM follow_ups f
                JOIN patients p ON p.id = f.patient_id
                JOIN doctors d ON d.id = f.doctor_id
                WHERE f.due_date = CURRENT_DATE
                  AND f.add_alert = TRUE
                ORDER BY f.due_time
                LIMIT 1
                """
            ).fetchone()

        return {"stats": stats, "queue": queue, "follow_up": follow_up}

    def get_doctors(self):
        with self.database.connection() as connection:
            return connection.execute(
                """
                SELECT id, name, specialty, is_available, credentials,
                       experience_years, room_number
                FROM doctors
                ORDER BY name
                """
            ).fetchall()

    def get_availability(self, department="All", visit_date=None):
        """Return doctors and the appointment times already taken that day."""
        with self.database.connection() as connection:
            doctors = connection.execute(
                """
                SELECT id, name, specialty, credentials, experience_years, room_number
                FROM doctors
                WHERE is_available = TRUE
                  AND (%s = 'All' OR specialty = %s)
                ORDER BY name
                """,
                (department, department),
            ).fetchall()

            booked_rows = connection.execute(
                """
                SELECT doctor_id, appointment_time
                FROM appointments
                WHERE visit_date = COALESCE(%s::date, CURRENT_DATE)
                """,
                (visit_date,),
            ).fetchall()

        booked_by_doctor = {}
        for row in booked_rows:
            booked_by_doctor.setdefault(row["doctor_id"], []).append(
                row["appointment_time"].strftime("%H:%M")
            )

        for doctor in doctors:
            doctor["booked_times"] = booked_by_doctor.get(doctor["id"], [])
        return doctors

    def get_patients(self, search_text=""):
        search_pattern = f"%{search_text.strip()}%"
        with self.database.connection() as connection:
            return connection.execute(
                """
                SELECT id, 'MC-' || LPAD(id::text, 6, '0') AS uhid,
                       name, phone, email, age, gender, blood_group, allergies
                FROM patients
                WHERE name ILIKE %s OR phone ILIKE %s
                ORDER BY name
                LIMIT 50
                """,
                (search_pattern, search_pattern),
            ).fetchall()

    def register_patient(self, details):
        """Add a new patient and return the saved row for the next screen."""
        with self.database.connection() as connection:
            existing_patient = connection.execute(
                "SELECT id FROM patients WHERE phone = %s",
                (details["phone"].strip(),),
            ).fetchone()
            if existing_patient:
                raise ValueError("A patient with this phone number already exists. Search and select them.")

            return connection.execute(
                """
                INSERT INTO patients (name, phone, age, gender)
                VALUES (%s, %s, %s, %s)
                RETURNING id, 'MC-' || LPAD(id::text, 6, '0') AS uhid,
                          name, phone, email, age, gender
                """,
                (
                    details["name"].strip(),
                    details["phone"].strip(),
                    details["age"],
                    details["gender"],
                ),
            ).fetchone()

    def get_patient_history(self, patient_id):
        with self.database.connection() as connection:
            patient = connection.execute(
                """
                SELECT id, 'MC-' || LPAD(id::text, 6, '0') AS uhid,
                       name, phone, email, age, gender, blood_group, allergies, created_at
                FROM patients WHERE id = %s
                """,
                (patient_id,),
            ).fetchone()

            if patient is None:
                return None

            appointments = connection.execute(
                """
                SELECT a.id, a.visit_date, a.appointment_time, a.status,
                       a.reason, a.token_number, a.mode, a.diagnosis,
                       a.prescription, a.lab_report,
                       d.id AS doctor_id, d.name AS doctor_name, d.specialty
                FROM appointments a
                JOIN doctors d ON d.id = a.doctor_id
                WHERE a.patient_id = %s
                ORDER BY a.visit_date DESC, a.appointment_time DESC
                """,
                (patient_id,),
            ).fetchall()

            follow_ups = connection.execute(
                """
                SELECT f.id, f.due_date, f.due_time, f.note, f.send_sms,
                       f.send_email, f.add_alert, d.id AS doctor_id,
                       d.name AS doctor_name, d.specialty
                FROM follow_ups f
                JOIN doctors d ON d.id = f.doctor_id
                WHERE f.patient_id = %s
                ORDER BY f.due_date DESC, f.due_time DESC
                """,
                (patient_id,),
            ).fetchall()

        return {"patient": patient, "appointments": appointments, "follow_ups": follow_ups}

    def get_follow_ups(self):
        with self.database.connection() as connection:
            return connection.execute(
                """
                SELECT f.id, f.due_date, f.due_time, p.id AS patient_id,
                       p.name AS patient_name, p.phone AS patient_phone,
                       d.id AS doctor_id, d.name AS doctor_name,
                       d.specialty, f.note, f.send_sms, f.send_email, f.add_alert
                FROM follow_ups f
                JOIN patients p ON p.id = f.patient_id
                JOIN doctors d ON d.id = f.doctor_id
                ORDER BY f.due_date, f.due_time
                """
            ).fetchall()

    def create_follow_up(self, details):
        with self.database.connection() as connection:
            patient = connection.execute(
                "SELECT id FROM patients WHERE id = %s",
                (details["patient_id"],),
            ).fetchone()
            doctor = connection.execute(
                "SELECT id FROM doctors WHERE id = %s",
                (details["doctor_id"],),
            ).fetchone()
            if patient is None:
                raise ValueError("Choose a patient from the list.")
            if doctor is None:
                raise ValueError("Choose a doctor from the list.")

            return connection.execute(
                """
                INSERT INTO follow_ups
                    (patient_id, doctor_id, due_date, due_time, note,
                     send_sms, send_email, add_alert)
                VALUES (%s, %s, %s, %s, %s, %s, %s, %s)
                RETURNING id, patient_id, doctor_id, due_date, due_time, note,
                          send_sms, send_email, add_alert
                """,
                (
                    details["patient_id"],
                    details["doctor_id"],
                    details["due_date"],
                    details["due_time"],
                    details.get("note", ""),
                    details.get("send_sms", True),
                    details.get("send_email", True),
                    details.get("add_alert", True),
                ),
            ).fetchone()

    def update_follow_up(self, follow_up_id, details):
        with self.database.connection() as connection:
            doctor = connection.execute(
                "SELECT id FROM doctors WHERE id = %s",
                (details["doctor_id"],),
            ).fetchone()
            if doctor is None:
                raise ValueError("Choose a doctor from the list.")

            follow_up = connection.execute(
                """
                UPDATE follow_ups
                SET doctor_id = %s, due_date = %s, due_time = %s, note = %s,
                    send_sms = %s, send_email = %s, add_alert = %s
                WHERE id = %s
                RETURNING id, patient_id, doctor_id, due_date, due_time, note,
                          send_sms, send_email, add_alert
                """,
                (
                    details["doctor_id"],
                    details["due_date"],
                    details["due_time"],
                    details.get("note", ""),
                    details.get("send_sms", True),
                    details.get("send_email", True),
                    details.get("add_alert", True),
                    follow_up_id,
                ),
            ).fetchone()
        return follow_up

    def book_appointment(self, details):
        """Find or create a patient, then reserve the selected OPD time."""
        appointment_date = details.get("appointment_date")
        appointment_time = details["appointment_time"]
        appointment_mode = details.get("mode", "In-Person OPD")
        with self.database.connection() as connection:
            doctor = connection.execute(
                "SELECT id FROM doctors WHERE id = %s AND is_available = TRUE",
                (details["doctor_id"],),
            ).fetchone()
            if doctor is None:
                raise ValueError("Choose a doctor who is currently available.")

            occupied_time = connection.execute(
                """
                SELECT id FROM appointments
                WHERE doctor_id = %s
                  AND visit_date = COALESCE(%s::date, CURRENT_DATE)
                  AND appointment_time = %s
                LIMIT 1
                """,
                (details["doctor_id"], appointment_date, appointment_time),
            ).fetchone()
            if occupied_time:
                raise ValueError("That time was just booked. Please choose another slot.")

            patient = connection.execute(
                "SELECT id FROM patients WHERE phone = %s",
                (details["phone"],),
            ).fetchone()

            if patient:
                patient_id = patient["id"]
                connection.execute(
                    "UPDATE patients SET name = %s, email = COALESCE(%s, email) WHERE id = %s",
                    (details["patient_name"], details.get("email") or None, patient_id),
                )
            else:
                patient = connection.execute(
                    """
                    INSERT INTO patients (name, phone, email)
                    VALUES (%s, %s, %s)
                    RETURNING id
                    """,
                    (details["patient_name"], details["phone"], details.get("email") or None),
                ).fetchone()
                patient_id = patient["id"]

            next_token = connection.execute(
                """
                SELECT COALESCE(MAX(token_number), 100) + 1 AS token_number
                FROM appointments
                WHERE visit_date = COALESCE(%s::date, CURRENT_DATE)
                """,
                (appointment_date,),
            ).fetchone()["token_number"]

            appointment_id = connection.execute(
                """
                INSERT INTO appointments
                    (patient_id, doctor_id, visit_date, appointment_time,
                     token_number, status, reason, mode)
                VALUES (%s, %s, COALESCE(%s::date, CURRENT_DATE), %s, %s,
                        'Waiting', %s, %s)
                RETURNING id
                """,
                (
                    patient_id,
                    details["doctor_id"],
                    appointment_date,
                    appointment_time,
                    next_token,
                    details.get("reason") or None,
                    appointment_mode,
                ),
            ).fetchone()["id"]

            appointment = connection.execute(
                """
                SELECT a.id, a.visit_date, a.appointment_time, a.token_number, a.mode,
                       p.id AS patient_id, p.name AS patient_name, p.phone,
                       p.email, p.age, p.gender, p.blood_group, p.allergies,
                       'MC-' || LPAD(p.id::text, 6, '0') AS uhid,
                       d.id AS doctor_id, d.name AS doctor_name, d.specialty
                FROM appointments a
                JOIN patients p ON p.id = a.patient_id
                JOIN doctors d ON d.id = a.doctor_id
                WHERE a.id = %s
                """,
                (appointment_id,),
            ).fetchone()

        booking_date = appointment["visit_date"]
        booking_reference = f"OPD-{booking_date:%Y%m%d}-{appointment['id']:04d}"
        return {
            **appointment,
            "booking_reference": booking_reference,
            "fee_amount": 50.0,
            "payment_status": "Not collected (demo)",
        }
