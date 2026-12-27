package com.mediopd.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class AdmissionController {
    private static final Logger LOGGER = LoggerFactory.getLogger(AdmissionController.class);
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final String sessionVerifyUrl;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    public AdmissionController(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            @Value("${admin.session.verify-url:}") String sessionVerifyUrl) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.sessionVerifyUrl = MediOpdApiApplication.resolveSessionVerifyUrl(sessionVerifyUrl);
    }

    @GetMapping("/admission-options")
    public Map<String, Object> options(
            @RequestHeader(value = "X-Doctor-Session", required = false) String sessionToken) {
        authorizeDoctor(sessionToken);
        return Map.of(
                "rooms", jdbc.queryForList("""
                        SELECT r.id, r.room_code, r.name, r.room_type, r.capacity, r.is_ac,
                               COALESCE(o.occupied, 0) AS occupied,
                               GREATEST(r.capacity - COALESCE(o.occupied, 0), 0)::int AS available_beds
                        FROM clinic_rooms r
                        LEFT JOIN LATERAL (
                            SELECT COUNT(*) AS occupied FROM admissions a
                            WHERE a.room_id = r.id AND a.status = 'Admitted'
                        ) o ON TRUE
                        WHERE r.room_type <> 'consultation' AND r.is_active = TRUE AND r.is_deleted = FALSE
                          AND r.capacity > COALESCE(o.occupied, 0)
                        ORDER BY CASE r.room_type WHEN 'general' THEN 0 ELSE 1 END, r.room_code
                        """),
                "care_staff", jdbc.queryForList("""
                        SELECT id, name, role FROM care_staff
                        WHERE is_active = TRUE AND is_deleted = FALSE
                        ORDER BY CASE role WHEN 'nurse' THEN 0 ELSE 1 END, name
                        """));
    }

    @GetMapping("/admissions")
    public Map<String, Object> currentAdmissions(
            @RequestHeader(value = "X-Doctor-Session", required = false) String sessionToken) {
        String username = authorizeDoctor(sessionToken);
        int doctorId = activeDoctorId(username);
        return Map.of("admissions", jdbc.queryForList("""
                SELECT a.id, a.patient_id, p.name AS patient_name, p.phone,
                       'MC-' || LPAD(p.id::text, 6, '0') AS uhid,
                       a.room_id, r.room_code, r.name AS room_name, a.bed_number,
                       a.care_staff_id, c.name AS care_staff_name, c.role AS care_staff_role,
                       a.admission_notes, a.admitted_at
                FROM admissions a
                JOIN patients p ON p.id = a.patient_id
                JOIN clinic_rooms r ON r.id = a.room_id
                JOIN care_staff c ON c.id = a.care_staff_id
                WHERE a.doctor_id = ? AND a.status = 'Admitted'
                ORDER BY a.admitted_at DESC, a.id DESC
                """, doctorId));
    }

    @PostMapping("/admissions")
    @Transactional
    public ResponseEntity<Map<String, Object>> admitPatient(
            @RequestHeader(value = "X-Doctor-Session", required = false) String sessionToken,
            @RequestBody(required = false) Map<String, Object> request) {
        String username = authorizeDoctor(sessionToken);
        int doctorId = activeDoctorId(username);
        Map<String, Object> details = request == null ? Map.of() : request;
        int patientId = requiredInt(details.get("patient_id"), "Choose a registered patient.");
        int roomId = requiredInt(details.get("room_id"), "Choose an admission room.");
        long careStaffId = requiredLong(details.get("care_staff_id"), "Assign a nurse or compounder.");
        String notes = text(details.get("admission_notes")).trim();
        if (notes.length() > 2000) throw new ApiException(400, "Admission notes must be 2,000 characters or fewer.");
        if (jdbc.queryForList("SELECT id FROM patients WHERE id = ?", patientId).isEmpty()) {
            throw new ApiException(404, "Patient was not found. Ask reception to register the patient first.");
        }
        if (jdbc.queryForList("SELECT id FROM care_staff WHERE id = ? AND is_active = TRUE AND is_deleted = FALSE FOR UPDATE", careStaffId).isEmpty()) {
            throw new ApiException(400, "Choose an active nurse or compounder from the list.");
        }
        List<Map<String, Object>> rooms = jdbc.queryForList("""
                SELECT id, room_code, name, capacity FROM clinic_rooms
                WHERE id = ? AND room_type <> 'consultation' AND is_active = TRUE AND is_deleted = FALSE
                FOR UPDATE
                """, roomId);
        if (rooms.isEmpty()) throw new ApiException(409, "This admission room is inactive or unavailable.");
        if (!jdbc.queryForList("SELECT id FROM admissions WHERE patient_id = ? AND status = 'Admitted'", patientId).isEmpty()) {
            throw new ApiException(409, "This patient already has an active admission.");
        }

        int capacity = ((Number) rooms.get(0).get("capacity")).intValue();
        int bedNumber = firstAvailableBed(roomId, capacity);
        if (bedNumber == 0) throw new ApiException(409, "This room is full. Refresh the room list and choose an open bed.");

        try {
            Map<String, Object> inserted = jdbc.queryForMap("""
                    INSERT INTO admissions (patient_id, doctor_id, room_id, bed_number, care_staff_id,
                                            admission_notes, admitted_by_username)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    RETURNING id
                    """, patientId, doctorId, roomId, bedNumber, careStaffId, notes, username.trim());
            Map<String, Object> admission = loadAdmission(inserted.get("id"));
            return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("admission", admission));
        } catch (DataIntegrityViolationException error) {
            throw new ApiException(409, "That bed or patient was just assigned. Refresh the page and try again.");
        }
    }

    @PostMapping("/admissions/{id}/discharge")
    @Transactional
    public Map<String, Object> dischargePatient(
            @RequestHeader(value = "X-Doctor-Session", required = false) String sessionToken,
            @PathVariable long id) {
        String username = authorizeDoctor(sessionToken);
        int doctorId = activeDoctorId(username);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                UPDATE admissions
                SET status = 'Discharged', discharged_by_username = ?, discharged_at = CURRENT_TIMESTAMP
                WHERE id = ? AND doctor_id = ? AND status = 'Admitted'
                RETURNING id
                """, username.trim(), id, doctorId);
        if (rows.isEmpty()) throw new ApiException(404, "Active admission was not found under your profile.");
        return Map.of("admission", loadAdmission(rows.get(0).get("id")));
    }

    private int activeDoctorId(String username) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT d.id FROM staff_accounts s
                JOIN doctors d ON d.id = s.doctor_id
                WHERE LOWER(s.username) = LOWER(?) AND s.role = 'doctor'
                  AND s.is_active = TRUE AND s.is_deleted = FALSE AND d.is_deleted = FALSE
                """, username.trim());
        if (rows.isEmpty()) throw new ApiException(403, "This doctor sign-in is not linked to an active doctor profile. Ask Admin to link it or create a sign-in from your doctor profile.");
        return ((Number) rows.get(0).get("id")).intValue();
    }

    private String authorizeDoctor(String sessionToken) {
        if (sessionToken == null || sessionToken.isBlank()) throw new ApiException(403, "Doctor sign-in is required.");
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(sessionVerifyUrl))
                    .timeout(Duration.ofSeconds(10))
                    .header("X-Session-Token", sessionToken)
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() == 401 || response.statusCode() == 403) {
                throw new ApiException(403, "Your doctor session has ended. Sign in again.");
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                LOGGER.warn("Doctor session verification failed at {} with HTTP {}", sessionVerifyUrl, response.statusCode());
                throw new ApiException(503, "Doctor session could not be verified.");
            }
            JsonNode session = objectMapper.readTree(response.body());
            if (!"doctor".equals(session.path("role").asText())) {
                throw new ApiException(403, "Doctor access is required for admissions.");
            }
            String username = session.path("username").asText("");
            if (username.isBlank()) throw new ApiException(403, "Doctor sign-in is required.");
            return username;
        } catch (ApiException error) {
            throw error;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            LOGGER.warn("Doctor session verification interrupted for {}: {}", sessionVerifyUrl, error.getMessage());
            throw new ApiException(503, "Doctor session could not be verified.");
        } catch (IOException | IllegalArgumentException error) {
            LOGGER.warn("Doctor session verification failed for {}: {} - {}",
                    sessionVerifyUrl, error.getClass().getSimpleName(), error.getMessage());
            throw new ApiException(503, "Doctor session could not be verified.");
        }
    }

    private int firstAvailableBed(int roomId, int capacity) {
        for (int bed = 1; bed <= capacity; bed++) {
            Boolean occupied = jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM admissions WHERE room_id = ? AND bed_number = ? AND status = 'Admitted')",
                    Boolean.class, roomId, bed);
            if (!Boolean.TRUE.equals(occupied)) return bed;
        }
        return 0;
    }

    private Map<String, Object> loadAdmission(Object id) {
        return jdbc.queryForMap("""
                SELECT a.id, a.patient_id, p.name AS patient_name, p.phone,
                       'MC-' || LPAD(p.id::text, 6, '0') AS uhid,
                       a.room_id, r.room_code, r.name AS room_name, a.bed_number,
                       a.care_staff_id, c.name AS care_staff_name, c.role AS care_staff_role,
                       a.admission_notes, a.status, a.admitted_at, a.discharged_at
                FROM admissions a
                JOIN patients p ON p.id = a.patient_id
                JOIN clinic_rooms r ON r.id = a.room_id
                JOIN care_staff c ON c.id = a.care_staff_id
                WHERE a.id = ?
                """, id);
    }

    private static int requiredInt(Object value, String message) {
        try {
            return Integer.parseInt(text(value).trim());
        } catch (NumberFormatException error) {
            throw new ApiException(400, message);
        }
    }

    private static long requiredLong(Object value, String message) {
        try {
            return Long.parseLong(text(value).trim());
        } catch (NumberFormatException error) {
            throw new ApiException(400, message);
        }
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
