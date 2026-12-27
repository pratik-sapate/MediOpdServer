-- Tables for the small MediOPD Care demo.
CREATE TABLE IF NOT EXISTS clinic_rooms (
    id SERIAL PRIMARY KEY,
    room_code VARCHAR(40) NOT NULL,
    name VARCHAR(100) NOT NULL,
    room_type VARCHAR(30) NOT NULL CHECK (room_type IN ('consultation', 'general', 'private')),
    capacity INTEGER NOT NULL DEFAULT 1 CHECK (capacity BETWEEN 1 AND 100),
    is_ac BOOLEAN NOT NULL DEFAULT FALSE,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    is_deleted BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE UNIQUE INDEX IF NOT EXISTS clinic_rooms_code_ci
    ON clinic_rooms (LOWER(room_code));

CREATE TABLE IF NOT EXISTS doctors (
    id SERIAL PRIMARY KEY,
    name VARCHAR(100) NOT NULL UNIQUE,
    specialty VARCHAR(100) NOT NULL,
    is_available BOOLEAN NOT NULL DEFAULT TRUE,
    credentials VARCHAR(60),
    experience_years INTEGER,
    room_number VARCHAR(30),
    room_id INTEGER REFERENCES clinic_rooms(id),
    start_date DATE,
    next_review_date DATE,
    is_deleted BOOLEAN NOT NULL DEFAULT FALSE
);

ALTER TABLE doctors ADD COLUMN IF NOT EXISTS is_deleted BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE doctors ADD COLUMN IF NOT EXISTS credentials VARCHAR(60);
ALTER TABLE doctors ADD COLUMN IF NOT EXISTS experience_years INTEGER;
ALTER TABLE doctors ADD COLUMN IF NOT EXISTS room_number VARCHAR(30);
ALTER TABLE doctors ADD COLUMN IF NOT EXISTS room_id INTEGER REFERENCES clinic_rooms(id);
ALTER TABLE doctors ADD COLUMN IF NOT EXISTS start_date DATE;
ALTER TABLE doctors ADD COLUMN IF NOT EXISTS next_review_date DATE;

CREATE TABLE IF NOT EXISTS patients (
    id SERIAL PRIMARY KEY,
    name VARCHAR(120) NOT NULL,
    phone VARCHAR(30) NOT NULL UNIQUE,
    email VARCHAR(160),
    age INTEGER CHECK (age IS NULL OR (age >= 0 AND age <= 130)),
    gender VARCHAR(30),
    blood_group VARCHAR(10),
    allergies TEXT,
    created_by_username VARCHAR(80),
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- These additions also update databases created before age and gender were added.
ALTER TABLE patients ADD COLUMN IF NOT EXISTS age INTEGER;
ALTER TABLE patients ADD COLUMN IF NOT EXISTS gender VARCHAR(30);
ALTER TABLE patients ADD COLUMN IF NOT EXISTS blood_group VARCHAR(10);
ALTER TABLE patients ADD COLUMN IF NOT EXISTS allergies TEXT;
ALTER TABLE patients ADD COLUMN IF NOT EXISTS created_by_username VARCHAR(80);

CREATE TABLE IF NOT EXISTS appointments (
    id SERIAL PRIMARY KEY,
    patient_id INTEGER NOT NULL REFERENCES patients(id),
    doctor_id INTEGER NOT NULL REFERENCES doctors(id),
    visit_date DATE NOT NULL DEFAULT CURRENT_DATE,
    appointment_time TIME NOT NULL,
    token_number INTEGER NOT NULL,
    status VARCHAR(30) NOT NULL DEFAULT 'Waiting'
        CHECK (status IN ('Waiting', 'In Consultation', 'Completed')),
    reason TEXT,
    mode VARCHAR(40) NOT NULL DEFAULT 'In-Person OPD',
    diagnosis TEXT,
    prescription TEXT,
    lab_report TEXT,
    created_by_username VARCHAR(80),
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (visit_date, token_number)
);

ALTER TABLE appointments ADD COLUMN IF NOT EXISTS mode VARCHAR(40) NOT NULL DEFAULT 'In-Person OPD';
ALTER TABLE appointments ADD COLUMN IF NOT EXISTS diagnosis TEXT;
ALTER TABLE appointments ADD COLUMN IF NOT EXISTS prescription TEXT;
ALTER TABLE appointments ADD COLUMN IF NOT EXISTS lab_report TEXT;
ALTER TABLE appointments ADD COLUMN IF NOT EXISTS created_by_username VARCHAR(80);
ALTER TABLE appointments ADD COLUMN IF NOT EXISTS created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP;

CREATE TABLE IF NOT EXISTS follow_ups (
    id SERIAL PRIMARY KEY,
    patient_id INTEGER NOT NULL REFERENCES patients(id),
    doctor_id INTEGER NOT NULL REFERENCES doctors(id),
    due_date DATE NOT NULL,
    due_time TIME NOT NULL,
    note TEXT NOT NULL DEFAULT '',
    send_sms BOOLEAN NOT NULL DEFAULT TRUE,
    send_email BOOLEAN NOT NULL DEFAULT TRUE,
    add_alert BOOLEAN NOT NULL DEFAULT TRUE
);

ALTER TABLE follow_ups ADD COLUMN IF NOT EXISTS send_sms BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE follow_ups ADD COLUMN IF NOT EXISTS send_email BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE follow_ups ADD COLUMN IF NOT EXISTS add_alert BOOLEAN NOT NULL DEFAULT TRUE;

CREATE TABLE IF NOT EXISTS staff_accounts (
    id BIGSERIAL PRIMARY KEY,
    username VARCHAR(80) NOT NULL,
    role VARCHAR(20) NOT NULL CHECK (role IN ('receptionist', 'doctor', 'admin')),
    doctor_id INTEGER REFERENCES doctors(id),
    start_date DATE,
    next_review_date DATE,
    password_salt TEXT NOT NULL,
    password_hash TEXT NOT NULL,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    is_deleted BOOLEAN NOT NULL DEFAULT FALSE,
    created_by VARCHAR(80),
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_login_at TIMESTAMP
);

ALTER TABLE staff_accounts ADD COLUMN IF NOT EXISTS is_deleted BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE staff_accounts ADD COLUMN IF NOT EXISTS doctor_id INTEGER REFERENCES doctors(id);
ALTER TABLE staff_accounts ADD COLUMN IF NOT EXISTS start_date DATE;
ALTER TABLE staff_accounts ADD COLUMN IF NOT EXISTS next_review_date DATE;
CREATE UNIQUE INDEX IF NOT EXISTS staff_accounts_username_ci
    ON staff_accounts (LOWER(username));
CREATE UNIQUE INDEX IF NOT EXISTS staff_accounts_doctor_id_unique
    ON staff_accounts (doctor_id) WHERE doctor_id IS NOT NULL;

CREATE TABLE IF NOT EXISTS admin_activity (
    id BIGSERIAL PRIMARY KEY,
    admin_username VARCHAR(80) NOT NULL,
    action VARCHAR(40) NOT NULL,
    target_type VARCHAR(40) NOT NULL,
    target_id BIGINT,
    summary VARCHAR(240) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS staff_reviews (
    id BIGSERIAL PRIMARY KEY,
    doctor_id INTEGER REFERENCES doctors(id),
    staff_account_id BIGINT REFERENCES staff_accounts(id),
    reviewer_username VARCHAR(80) NOT NULL,
    review_date DATE NOT NULL DEFAULT CURRENT_DATE,
    rating SMALLINT NOT NULL CHECK (rating BETWEEN 1 AND 5),
    notes VARCHAR(2000) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK ((doctor_id IS NOT NULL) <> (staff_account_id IS NOT NULL))
);

CREATE INDEX IF NOT EXISTS staff_reviews_doctor_date_idx
    ON staff_reviews (doctor_id, review_date DESC) WHERE doctor_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS staff_reviews_account_date_idx
    ON staff_reviews (staff_account_id, review_date DESC) WHERE staff_account_id IS NOT NULL;

CREATE TABLE IF NOT EXISTS care_staff (
    id BIGSERIAL PRIMARY KEY,
    name VARCHAR(100) NOT NULL,
    role VARCHAR(20) NOT NULL CHECK (role IN ('nurse', 'compounder')),
    phone VARCHAR(30),
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    is_deleted BOOLEAN NOT NULL DEFAULT FALSE,
    created_by VARCHAR(80),
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS admissions (
    id BIGSERIAL PRIMARY KEY,
    patient_id INTEGER NOT NULL REFERENCES patients(id),
    doctor_id INTEGER NOT NULL REFERENCES doctors(id),
    room_id INTEGER NOT NULL REFERENCES clinic_rooms(id),
    bed_number INTEGER NOT NULL CHECK (bed_number BETWEEN 1 AND 100),
    care_staff_id BIGINT NOT NULL REFERENCES care_staff(id),
    status VARCHAR(20) NOT NULL DEFAULT 'Admitted' CHECK (status IN ('Admitted', 'Discharged')),
    admission_notes VARCHAR(2000) NOT NULL DEFAULT '',
    admitted_by_username VARCHAR(80) NOT NULL,
    admitted_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    discharged_by_username VARCHAR(80),
    discharged_at TIMESTAMP
);

CREATE UNIQUE INDEX IF NOT EXISTS admissions_active_patient_unique
    ON admissions (patient_id) WHERE status = 'Admitted';
CREATE UNIQUE INDEX IF NOT EXISTS admissions_active_bed_unique
    ON admissions (room_id, bed_number) WHERE status = 'Admitted';
CREATE INDEX IF NOT EXISTS admissions_doctor_status_idx
    ON admissions (doctor_id, status, admitted_at DESC);

INSERT INTO clinic_rooms (room_code, name, room_type, capacity, is_ac) VALUES
    ('GEN-01', 'General Ward 1', 'general', 10, FALSE),
    ('GEN-02', 'General Ward 2', 'general', 10, FALSE),
    ('AC-01', 'AC Room 1', 'private', 1, TRUE),
    ('AC-02', 'AC Room 2', 'private', 1, TRUE),
    ('AC-03', 'AC Room 3', 'private', 1, TRUE),
    ('AC-04', 'AC Room 4', 'private', 1, TRUE),
    ('AC-05', 'AC Room 5', 'private', 1, TRUE),
    ('AC-06', 'AC Room 6', 'private', 1, TRUE),
    ('PR-01', 'Private Non-AC 1', 'private', 1, FALSE),
    ('PR-02', 'Private Non-AC 2', 'private', 1, FALSE),
    ('PR-03', 'Private Non-AC 3', 'private', 1, FALSE),
    ('PR-04', 'Private Non-AC 4', 'private', 1, FALSE),
    ('PR-05', 'Private Non-AC 5', 'private', 1, FALSE),
    ('PR-06', 'Private Non-AC 6', 'private', 1, FALSE),
    ('PR-07', 'Private Non-AC 7', 'private', 1, FALSE),
    ('PR-08', 'Private Non-AC 8', 'private', 1, FALSE),
    ('PR-09', 'Private Non-AC 9', 'private', 1, FALSE),
    ('PR-10', 'Private Non-AC 10', 'private', 1, FALSE)
ON CONFLICT DO NOTHING;

INSERT INTO doctors (name, specialty, is_available, credentials, experience_years, room_number) VALUES
    ('Dr. Robert Chen', 'Cardiology', TRUE, 'MD', 12, '204'),
    ('Dr. Sarah Jenkins', 'Pediatrics', TRUE, 'MBBS', 8, '108'),
    ('Dr. William Smith', 'General Medicine', TRUE, 'MD', 20, '110'),
    ('Dr. Aisha Patel', 'Dermatology', TRUE, 'MD', 10, '215'),
    ('Dr. David Kim', 'Orthopedics', TRUE, 'MS', 9, '302'),
    ('Dr. Meera Shah', 'Neurology', TRUE, 'MD', 11, '208'),
    ('Dr. Olivia Davis', 'ENT', FALSE, 'MBBS', 7, '115'),
    ('Dr. James Wilson', 'Ophthalmology', FALSE, 'MD', 14, '220'),
    ('Dr. Amit Mehta', 'Orthopedics', TRUE, 'MS', 15, '302')
ON CONFLICT (name) DO UPDATE SET
    credentials = COALESCE(doctors.credentials, EXCLUDED.credentials),
    experience_years = COALESCE(doctors.experience_years, EXCLUDED.experience_years),
    room_number = COALESCE(doctors.room_number, EXCLUDED.room_number);

INSERT INTO clinic_rooms (room_code, name, room_type, capacity, is_ac)
SELECT DISTINCT room_number, 'Consultation Room ' || room_number, 'consultation', 1, FALSE
FROM doctors
WHERE room_number IS NOT NULL AND BTRIM(room_number) <> ''
ON CONFLICT DO NOTHING;

UPDATE doctors d
SET room_id = r.id
FROM clinic_rooms r
WHERE d.room_id IS NULL
  AND r.room_type = 'consultation'
  AND LOWER(r.room_code) = LOWER(d.room_number);

INSERT INTO patients (name, phone, email, age, gender, blood_group, allergies) VALUES
    ('Alice Johnson', '9000000101', 'alice@example.com', 29, 'Female', 'A+', ''),
    ('Michael Brown', '9000000102', 'michael@example.com', 42, 'Male', 'O+', ''),
    ('Emma Watson', '9000000103', 'emma@example.com', 34, 'Female', 'B+', ''),
    ('John Doe', '9000000104', 'john@example.com', 50, 'Male', 'AB+', ''),
    ('Sarah Connor', '+1 555-0199', 'sarah@example.com', 34, 'Female', 'O+', 'Penicillin')
ON CONFLICT (phone) DO UPDATE SET
    age = COALESCE(patients.age, EXCLUDED.age),
    gender = COALESCE(patients.gender, EXCLUDED.gender),
    blood_group = COALESCE(patients.blood_group, EXCLUDED.blood_group),
    allergies = COALESCE(patients.allergies, EXCLUDED.allergies);

INSERT INTO appointments
    (patient_id, doctor_id, visit_date, appointment_time, token_number, status, reason)
SELECT p.id, d.id, CURRENT_DATE, sample.appointment_time, sample.token_number,
       sample.status, sample.reason
FROM (VALUES
    ('9000000101', 'Dr. Robert Chen', TIME '09:30', 101, 'Completed', 'Regular check-up'),
    ('9000000102', 'Dr. Sarah Jenkins', TIME '10:00', 102, 'In Consultation', 'Fever'),
    ('9000000103', 'Dr. Robert Chen', TIME '10:30', 103, 'Waiting', 'Headache')
) AS sample(phone, doctor_name, appointment_time, token_number, status, reason)
JOIN patients p ON p.phone = sample.phone
JOIN doctors d ON d.name = sample.doctor_name
ON CONFLICT (visit_date, token_number) DO NOTHING;

INSERT INTO appointments
    (patient_id, doctor_id, visit_date, appointment_time, token_number, status,
     reason, diagnosis, prescription, lab_report)
SELECT p.id, d.id, sample.visit_date, sample.appointment_time, sample.token_number,
       'Completed', sample.reason, sample.diagnosis, sample.prescription, sample.lab_report
FROM (VALUES
    (DATE '2023-10-10', TIME '09:30', 932, '+1 555-0199', 'Dr. Robert Chen', 'Blood pressure follow-up.', 'Mild Hypertension, elevated heart rate.', 'Amlodipine 5mg - Once daily for 30 days.', 'Blood pressure review: 148/92 mmHg.'),
    (DATE '2023-05-12', TIME '10:00', 933, '+1 555-0199', 'Dr. William Smith', 'Fever and fatigue visit.', 'Viral Fever & Fatigue.', 'Paracetamol 650mg, Vitamin C.', 'CBC: within expected range.'),
    (DATE '2023-02-08', TIME '11:00', 934, '+1 555-0199', 'Dr. Robert Chen', 'Blood pressure review.', 'Elevated blood pressure.', 'Lifestyle changes; continue medication.', 'ECG: normal sinus rhythm.'),
    (DATE '2022-11-20', TIME '09:00', 935, '+1 555-0199', 'Dr. Aisha Patel', 'Skin irritation visit.', 'Seasonal skin irritation.', 'Moisturizer as needed.', 'No lab test requested.')
) AS sample(visit_date, appointment_time, token_number, phone, doctor_name, reason, diagnosis, prescription, lab_report)
JOIN patients p ON p.phone = sample.phone
JOIN doctors d ON d.name = sample.doctor_name
ON CONFLICT (visit_date, token_number) DO NOTHING;

INSERT INTO follow_ups (patient_id, doctor_id, due_date, due_time, note)
SELECT p.id, d.id, CURRENT_DATE, TIME '14:00', 'Review after the last visit'
FROM patients p
JOIN doctors d ON d.name = 'Dr. William Smith'
WHERE p.phone = '9000000104'
  AND NOT EXISTS (
      SELECT 1 FROM follow_ups f
      WHERE f.patient_id = p.id AND f.due_date = CURRENT_DATE
  );

INSERT INTO follow_ups (patient_id, doctor_id, due_date, due_time, note)
SELECT p.id, d.id, DATE '2023-11-15', TIME '09:30', 'Review blood pressure and medication tolerance after 30 days.'
FROM patients p
JOIN doctors d ON d.name = 'Dr. Robert Chen'
WHERE p.phone = '+1 555-0199'
  AND NOT EXISTS (
      SELECT 1 FROM follow_ups f
      WHERE f.patient_id = p.id AND f.due_date = DATE '2023-11-15'
  );
