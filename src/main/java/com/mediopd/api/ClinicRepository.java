package com.mediopd.api;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class ClinicRepository {
    private static final DateTimeFormatter SLOT_TIME = DateTimeFormatter.ofPattern("HH:mm");
    private final JdbcTemplate jdbc;

    public ClinicRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Map<String, Object> getDashboard() {
        Map<String, Object> stats = jdbc.queryForMap("""
                SELECT
                    (SELECT COUNT(*) FROM appointments
                     WHERE visit_date = CURRENT_DATE) AS opd_count,
                    (SELECT COUNT(*) FROM appointments
                     WHERE visit_date = CURRENT_DATE AND status = 'Waiting') AS waiting_count,
                    (SELECT COUNT(*) FROM follow_ups
                     WHERE due_date = CURRENT_DATE AND add_alert = TRUE) AS follow_ups_due,
                    (SELECT COUNT(*) FROM doctors WHERE is_available AND is_deleted = FALSE) AS doctors_available,
                    (SELECT COUNT(*) FROM doctors WHERE is_deleted = FALSE) AS doctors_total
                """);

        List<Map<String, Object>> queue = jdbc.queryForList("""
                SELECT a.id, a.token_number, p.name AS patient_name,
                       d.name AS doctor_name, d.specialty, a.appointment_time,
                       a.status, p.id AS patient_id
                FROM appointments a
                JOIN patients p ON p.id = a.patient_id
                JOIN doctors d ON d.id = a.doctor_id
                WHERE a.visit_date = CURRENT_DATE
                ORDER BY a.appointment_time, a.token_number
                """);

        List<Map<String, Object>> followUps = jdbc.queryForList("""
                SELECT f.id, p.name AS patient_name, p.id AS patient_id,
                       f.due_time, d.name AS doctor_name
                FROM follow_ups f
                JOIN patients p ON p.id = f.patient_id
                JOIN doctors d ON d.id = f.doctor_id
                WHERE f.due_date = CURRENT_DATE
                  AND f.add_alert = TRUE
                ORDER BY f.due_time
                LIMIT 1
                """);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("stats", stats);
        result.put("queue", queue);
        result.put("follow_up", followUps.isEmpty() ? null : followUps.get(0));
        return result;
    }

    public List<Map<String, Object>> getDoctors() {
        return jdbc.queryForList("""
                SELECT id, name, specialty, is_available, credentials,
                       experience_years, room_number
                FROM doctors
                WHERE is_deleted = FALSE
                ORDER BY name
                """);
    }

    public List<Map<String, Object>> getAvailability(String department, String visitDate) {
        List<Map<String, Object>> doctors = jdbc.queryForList("""
                SELECT id, name, specialty, credentials, experience_years, room_number
                FROM doctors
                WHERE is_available = TRUE AND is_deleted = FALSE
                  AND (? = 'All' OR specialty = ?)
                ORDER BY name
                """, department, department);

        List<Map<String, Object>> bookedRows = jdbc.queryForList("""
                SELECT doctor_id, appointment_time
                FROM appointments
                WHERE visit_date = COALESCE(?::date, CURRENT_DATE)
                """, visitDate);

        Map<Object, List<String>> bookedByDoctor = new LinkedHashMap<>();
        for (Map<String, Object> row : bookedRows) {
            Object rawTime = row.get("appointment_time");
            LocalTime time = rawTime instanceof LocalTime localTime
                    ? localTime
                    : LocalTime.parse(String.valueOf(rawTime));
            bookedByDoctor.computeIfAbsent(row.get("doctor_id"), key -> new ArrayList<>()).add(time.format(SLOT_TIME));
        }
        for (Map<String, Object> doctor : doctors) {
            doctor.put("booked_times", bookedByDoctor.getOrDefault(doctor.get("id"), List.of()));
        }
        return doctors;
    }

    public List<Map<String, Object>> getPatients(String searchText) {
        String searchPattern = "%" + searchText.trim() + "%";
        return jdbc.queryForList("""
                SELECT id, 'MC-' || LPAD(id::text, 6, '0') AS uhid,
                       name, phone, email, age, gender, blood_group, allergies
                FROM patients
                WHERE name ILIKE ? OR phone ILIKE ?
                ORDER BY name
                LIMIT 50
                """, searchPattern, searchPattern);
    }

    @Transactional
    public Map<String, Object> registerPatient(Map<String, Object> details) {
        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT id FROM patients WHERE phone = ?", string(details.get("phone")).trim());
        if (!existing.isEmpty()) {
            throw new IllegalArgumentException(
                    "A patient with this phone number already exists. Search and select them.");
        }

        return jdbc.queryForMap("""
                INSERT INTO patients (name, phone, age, gender, created_by_username)
                VALUES (?, ?, ?, ?, ?)
                RETURNING id, 'MC-' || LPAD(id::text, 6, '0') AS uhid,
                          name, phone, email, age, gender
                """, string(details.get("name")).trim(), string(details.get("phone")).trim(),
                details.get("age"), details.get("gender"), details.get("created_by_username"));
    }

    public Map<String, Object> getPatientHistory(int patientId) {
        List<Map<String, Object>> patients = jdbc.queryForList("""
                SELECT id, 'MC-' || LPAD(id::text, 6, '0') AS uhid,
                       name, phone, email, age, gender, blood_group, allergies, created_at
                FROM patients WHERE id = ?
                """, patientId);
        if (patients.isEmpty()) {
            return null;
        }

        List<Map<String, Object>> appointments = jdbc.queryForList("""
                SELECT a.id, a.visit_date, a.appointment_time, a.status,
                       a.reason, a.token_number, a.mode, a.diagnosis,
                       a.prescription, a.lab_report,
                       d.id AS doctor_id, d.name AS doctor_name, d.specialty
                FROM appointments a
                JOIN doctors d ON d.id = a.doctor_id
                WHERE a.patient_id = ?
                ORDER BY a.visit_date DESC, a.appointment_time DESC
                """, patientId);

        List<Map<String, Object>> followUps = jdbc.queryForList("""
                SELECT f.id, f.due_date, f.due_time, f.note, f.send_sms,
                       f.send_email, f.add_alert, d.id AS doctor_id,
                       d.name AS doctor_name, d.specialty
                FROM follow_ups f
                JOIN doctors d ON d.id = f.doctor_id
                WHERE f.patient_id = ?
                ORDER BY f.due_date DESC, f.due_time DESC
                """, patientId);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("patient", patients.get(0));
        result.put("appointments", appointments);
        result.put("follow_ups", followUps);
        return result;
    }

    public List<Map<String, Object>> getFollowUps() {
        return jdbc.queryForList("""
                SELECT f.id, f.due_date, f.due_time, p.id AS patient_id,
                       p.name AS patient_name, p.phone AS patient_phone,
                       d.id AS doctor_id, d.name AS doctor_name,
                       d.specialty, f.note, f.send_sms, f.send_email, f.add_alert
                FROM follow_ups f
                JOIN patients p ON p.id = f.patient_id
                JOIN doctors d ON d.id = f.doctor_id
                ORDER BY f.due_date, f.due_time
                """);
    }

    @Transactional
    public Map<String, Object> createFollowUp(Map<String, Object> details) {
        int patientId = integer(details.get("patient_id"));
        int doctorId = integer(details.get("doctor_id"));
        if (jdbc.queryForList("SELECT id FROM patients WHERE id = ?", patientId).isEmpty()) {
            throw new IllegalArgumentException("Choose a patient from the list.");
        }
        if (jdbc.queryForList("SELECT id FROM doctors WHERE id = ? AND is_deleted = FALSE", doctorId).isEmpty()) {
            throw new IllegalArgumentException("Choose a doctor from the list.");
        }

        return jdbc.queryForMap("""
                INSERT INTO follow_ups
                    (patient_id, doctor_id, due_date, due_time, note,
                     send_sms, send_email, add_alert)
                VALUES (?, ?, ?::date, ?::time, ?, ?, ?, ?)
                RETURNING id, patient_id, doctor_id, due_date, due_time, note,
                          send_sms, send_email, add_alert
                """, patientId, doctorId, details.get("due_date"), details.get("due_time"),
                details.getOrDefault("note", ""), details.getOrDefault("send_sms", true),
                details.getOrDefault("send_email", true), details.getOrDefault("add_alert", true));
    }

    @Transactional
    public Map<String, Object> updateFollowUp(int followUpId, Map<String, Object> details) {
        int doctorId = integer(details.get("doctor_id"));
        if (jdbc.queryForList("SELECT id FROM doctors WHERE id = ? AND is_deleted = FALSE", doctorId).isEmpty()) {
            throw new IllegalArgumentException("Choose a doctor from the list.");
        }

        List<Map<String, Object>> followUps = jdbc.queryForList("""
                UPDATE follow_ups
                SET doctor_id = ?, due_date = ?::date, due_time = ?::time, note = ?,
                    send_sms = ?, send_email = ?, add_alert = ?
                WHERE id = ?
                RETURNING id, patient_id, doctor_id, due_date, due_time, note,
                          send_sms, send_email, add_alert
                """, doctorId, details.get("due_date"), details.get("due_time"),
                details.getOrDefault("note", ""), details.getOrDefault("send_sms", true),
                details.getOrDefault("send_email", true), details.getOrDefault("add_alert", true), followUpId);
        return followUps.isEmpty() ? null : followUps.get(0);
    }

    @Transactional
    public Map<String, Object> bookAppointment(Map<String, Object> details) {
        Object appointmentDate = details.get("appointment_date");
        int doctorId = integer(details.get("doctor_id"));
        Object appointmentTime = details.get("appointment_time");
        Object appointmentMode = details.getOrDefault("mode", "In-Person OPD");

        if (jdbc.queryForList(
                "SELECT id FROM doctors WHERE id = ? AND is_available = TRUE AND is_deleted = FALSE", doctorId).isEmpty()) {
            throw new IllegalArgumentException("Choose a doctor who is currently available.");
        }

        List<Map<String, Object>> occupied = jdbc.queryForList("""
                SELECT id FROM appointments
                WHERE doctor_id = ?
                  AND visit_date = COALESCE(?::date, CURRENT_DATE)
                  AND appointment_time = ?::time
                LIMIT 1
                """, doctorId, appointmentDate, appointmentTime);
        if (!occupied.isEmpty()) {
            throw new IllegalArgumentException("That time was just booked. Please choose another slot.");
        }

        String phone = string(details.get("phone"));
        List<Map<String, Object>> patients = jdbc.queryForList(
                "SELECT id FROM patients WHERE phone = ?", phone);
        int patientId;
        if (!patients.isEmpty()) {
            patientId = integer(patients.get(0).get("id"));
            jdbc.update("""
                    UPDATE patients SET name = ?, email = COALESCE(?, email) WHERE id = ?
                    """, details.get("patient_name"), blankToNull(details.get("email")), patientId);
        } else {
            Map<String, Object> insertedPatient = jdbc.queryForMap("""
                    INSERT INTO patients (name, phone, email, created_by_username)
                    VALUES (?, ?, ?, ?)
                    RETURNING id
                    """, details.get("patient_name"), phone, blankToNull(details.get("email")),
                    blankToNull(details.get("created_by_username")));
            patientId = integer(insertedPatient.get("id"));
        }

        List<Map<String, Object>> nextTokens = jdbc.queryForList("""
                SELECT COALESCE(MAX(token_number), 100) + 1 AS token_number
                FROM appointments
                WHERE visit_date = COALESCE(?::date, CURRENT_DATE)
                """, appointmentDate);
        int tokenNumber = integer(nextTokens.get(0).get("token_number"));

        Map<String, Object> insertedAppointment = jdbc.queryForMap("""
                INSERT INTO appointments
                    (patient_id, doctor_id, visit_date, appointment_time,
                     token_number, status, reason, mode, created_by_username)
                VALUES (?, ?, COALESCE(?::date, CURRENT_DATE), ?::time, ?,
                        'Waiting', ?, ?, ?)
                RETURNING id
                """, patientId, doctorId, appointmentDate, appointmentTime, tokenNumber,
                blankToNull(details.get("reason")), appointmentMode, blankToNull(details.get("created_by_username")));
        int appointmentId = integer(insertedAppointment.get("id"));

        Map<String, Object> appointment = jdbc.queryForMap("""
                SELECT a.id, a.visit_date, a.appointment_time, a.token_number, a.mode,
                       p.id AS patient_id, p.name AS patient_name, p.phone,
                       p.email, p.age, p.gender, p.blood_group, p.allergies,
                       'MC-' || LPAD(p.id::text, 6, '0') AS uhid,
                       d.id AS doctor_id, d.name AS doctor_name, d.specialty
                FROM appointments a
                JOIN patients p ON p.id = a.patient_id
                JOIN doctors d ON d.id = a.doctor_id
                WHERE a.id = ?
                """, appointmentId);

        Object rawDate = appointment.get("visit_date");
        LocalDate bookingDate = rawDate instanceof LocalDate localDate
                ? localDate
                : LocalDate.parse(String.valueOf(rawDate));
        Map<String, Object> response = new LinkedHashMap<>(appointment);
        response.put("booking_reference", String.format("OPD-%s-%04d", bookingDate.format(DateTimeFormatter.BASIC_ISO_DATE), appointmentId));
        response.put("fee_amount", 50.0);
        response.put("payment_status", "Not collected (demo)");
        return response;
    }

    private static Object blankToNull(Object value) {
        return value == null || String.valueOf(value).isBlank() ? null : value;
    }

    private static String string(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static int integer(Object value) {
        return value instanceof Number number
                ? number.intValue()
                : Integer.parseInt(String.valueOf(value));
    }
}
