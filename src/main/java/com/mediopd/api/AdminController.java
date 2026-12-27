package com.mediopd.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin")
public class AdminController {
    private static final int PASSWORD_ITERATIONS = 210_000;
    private static final int PASSWORD_BYTES = 32;
    private static final List<String> STAFF_ROLES = List.of("admin", "receptionist");
    private final JdbcTemplate jdbc;
    private final String sessionVerifyUrl;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();
    private final SecureRandom secureRandom = new SecureRandom();
    private final Map<String, ArrayDeque<Long>> failedLogins = new LinkedHashMap<>();

    public AdminController(
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            @Value("${admin.session.verify-url}") String sessionVerifyUrl) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.sessionVerifyUrl = sessionVerifyUrl;
    }

    @PostMapping("/authenticate")
    public Map<String, Object> authenticate(
            @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> details = body == null ? Map.of() : body;
        String username = text(details.get("username")).trim();
        String role = text(details.get("role"));
        String password = text(details.get("password"));
        String loginKey = username.toLowerCase(Locale.ROOT);
        if (isLoginThrottled(loginKey)) {
            throw new ApiException(429, "Too many attempts. Try again in 15 minutes.");
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, username, password_salt, password_hash FROM staff_accounts "
                        + "WHERE LOWER(username) = LOWER(?) AND role = ? AND is_active = TRUE AND is_deleted = FALSE",
                username, role);
        Map<String, Object> account = rows.isEmpty() ? null : rows.get(0);
        boolean matches;
        if (account == null) {
            deriveHash(password, "00000000000000000000000000000000");
            matches = false;
        } else {
            matches = passwordMatches(password, text(account.get("password_salt")), text(account.get("password_hash")));
        }
        if (!matches) {
            recordLoginFailure(loginKey);
            throw new ApiException(401, "Username or password is incorrect.");
        }
        clearLoginFailures(loginKey);
        jdbc.update("UPDATE staff_accounts SET last_login_at = CURRENT_TIMESTAMP WHERE id = ?", account.get("id"));
        return Map.of("username", account.get("username"));
    }

    @GetMapping("/overview")
    public Map<String, Object> overview(@RequestHeader(value = "X-Admin-Session", required = false) String sessionToken) {
        authorize(sessionToken);
        return jdbc.queryForMap("""
                SELECT
                    (SELECT COUNT(*)::int FROM doctors WHERE is_deleted = FALSE) AS doctors_total,
                    (SELECT COUNT(*)::int FROM doctors WHERE is_available = TRUE AND is_deleted = FALSE) AS doctors_available,
                    (SELECT COUNT(*)::int FROM staff_accounts WHERE is_active = TRUE AND is_deleted = FALSE) AS active_staff,
                    (SELECT COUNT(*)::int FROM appointments WHERE visit_date = CURRENT_DATE) AS appointments_today,
                    (SELECT COUNT(*)::int FROM patients) AS patients_total
                """);
    }

    @GetMapping("/doctors")
    public Map<String, Object> doctors(@RequestHeader(value = "X-Admin-Session", required = false) String sessionToken) {
        authorize(sessionToken);
        return Map.of("doctors", jdbc.queryForList(
                """
                SELECT d.id, d.name, d.specialty, d.is_available, d.is_deleted, d.credentials,
                       d.experience_years, d.room_number, d.start_date, d.next_review_date,
                       s.id AS login_staff_id, s.username AS login_username,
                       s.is_active AS login_is_active, s.is_deleted AS login_is_deleted,
                       latest_review.review_date AS last_review_date, latest_review.rating AS last_review_rating,
                       latest_review.notes AS last_review_notes
                FROM doctors d
                LEFT JOIN staff_accounts s ON s.doctor_id = d.id AND s.role = 'doctor'
                LEFT JOIN LATERAL (
                    SELECT review_date, rating, notes FROM staff_reviews
                    WHERE doctor_id = d.id ORDER BY review_date DESC, id DESC LIMIT 1
                ) latest_review ON TRUE
                ORDER BY d.name
                """));
    }

    @PostMapping("/doctors")
    @Transactional
    public ResponseEntity<Map<String, Object>> createDoctor(
            @RequestHeader(value = "X-Admin-Session", required = false) String sessionToken,
            @RequestBody(required = false) Map<String, Object> body) {
        authorize(sessionToken);
        Map<String, Object> details = body == null ? Map.of() : body;
        String name = text(details.get("name")).trim();
        String specialty = text(details.get("specialty")).trim();
        String credentials = text(details.get("credentials")).trim();
        String roomNumber = text(details.get("room_number")).trim();
        Integer experience = optionalInteger(details.get("experience_years"));
        String startDate = optionalDate(details.get("start_date"), "start date");
        String nextReviewDate = optionalDate(details.get("next_review_date"), "next review date");
        boolean createLogin = Boolean.TRUE.equals(details.get("create_login"));
        String loginUsername = text(details.get("login_username")).trim();
        String loginPassword = text(details.get("login_password"));
        validateDoctor(name, specialty, credentials, roomNumber, experience);
        if (createLogin) validateStaffCredentials(loginUsername, loginPassword);
        try {
            Map<String, Object> inserted = jdbc.queryForMap("""
                    INSERT INTO doctors (name, specialty, is_available, credentials, experience_years, room_number, start_date, next_review_date)
                    VALUES (?, ?, ?, ?, ?, ?, ?::date, ?::date)
                    RETURNING id
                    """, name, specialty, booleanValue(details.get("is_available"), true),
                    blankToNull(credentials), experience, blankToNull(roomNumber), startDate, nextReviewDate);
            Object doctorId = inserted.get("id");
            if (createLogin) insertDoctorLogin(doctorId, loginUsername, loginPassword, text(details.get("admin_username")), startDate);
            Map<String, Object> doctor = loadDoctor(doctorId);
            logActivity(text(details.get("admin_username")), "created", "doctor", doctorId,
                    "Added doctor " + name + " (" + specialty + ").");
            if (createLogin) logActivity(text(details.get("admin_username")), "created", "staff", doctor.get("login_staff_id"),
                    "Created doctor sign-in account " + loginUsername + ".");
            return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("doctor", doctor));
        } catch (DataIntegrityViolationException error) {
            throw new ApiException(409, "A doctor with this name already exists.");
        }
    }

    @PatchMapping("/doctors/{id}")
    @Transactional
    public Map<String, Object> updateDoctor(
            @RequestHeader(value = "X-Admin-Session", required = false) String sessionToken,
            @PathVariable int id,
            @RequestBody(required = false) Map<String, Object> body) {
        authorize(sessionToken);
        Map<String, Object> details = body == null ? Map.of() : body;
        String name = text(details.get("name")).trim();
        String specialty = text(details.get("specialty")).trim();
        String credentials = text(details.get("credentials")).trim();
        String roomNumber = text(details.get("room_number")).trim();
        Integer experience = optionalInteger(details.get("experience_years"));
        String startDate = optionalDate(details.get("start_date"), "start date");
        String nextReviewDate = optionalDate(details.get("next_review_date"), "next review date");
        boolean createLogin = Boolean.TRUE.equals(details.get("create_login"));
        String loginUsername = text(details.get("login_username")).trim();
        String loginPassword = text(details.get("login_password"));
        validateDoctor(name, specialty, credentials, roomNumber, experience);
        if (createLogin) {
            if (!jdbc.queryForList("SELECT id FROM staff_accounts WHERE doctor_id = ?", id).isEmpty()) {
                throw new ApiException(409, "This doctor already has a sign-in account.");
            }
            validateStaffCredentials(loginUsername, loginPassword);
        }
        if (!(details.get("is_available") instanceof Boolean available)) {
            throw new ApiException(400, "Choose whether the doctor is available.");
        }
        try {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    UPDATE doctors SET name = ?, specialty = ?, is_available = ?, credentials = ?,
                        experience_years = ?, room_number = ?, start_date = ?::date, next_review_date = ?::date
                    WHERE id = ? AND is_deleted = FALSE
                    RETURNING id
                    """, name, specialty, available, blankToNull(credentials), experience,
                    blankToNull(roomNumber), startDate, nextReviewDate, id);
            if (rows.isEmpty()) throw new ApiException(404, "Doctor not found.");
            if (createLogin) insertDoctorLogin(rows.get(0).get("id"), loginUsername, loginPassword, text(details.get("admin_username")), startDate);
            Map<String, Object> doctor = loadDoctor(rows.get(0).get("id"));
            logActivity(text(details.get("admin_username")), "updated", "doctor", id,
                    "Updated " + name + "; " + (available ? "available" : "unavailable") + ".");
            if (createLogin) logActivity(text(details.get("admin_username")), "created", "staff", doctor.get("login_staff_id"),
                    "Created doctor sign-in account " + loginUsername + ".");
            return Map.of("doctor", doctor);
        } catch (DataIntegrityViolationException error) {
            throw new ApiException(409, "A doctor with this name already exists.");
        }
    }

    @DeleteMapping("/doctors/{id}")
    @Transactional
    public Map<String, Object> deleteDoctor(
            @RequestHeader(value = "X-Admin-Session", required = false) String sessionToken,
            @PathVariable int id,
            @RequestBody(required = false) Map<String, Object> body) {
        authorize(sessionToken);
        Map<String, Object> details = body == null ? Map.of() : body;
        List<Map<String, Object>> rows = jdbc.queryForList("""
                UPDATE doctors SET is_deleted = TRUE, is_available = FALSE
                WHERE id = ? AND is_deleted = FALSE
                RETURNING id
                """, id);
        if (rows.isEmpty()) throw new ApiException(404, "Doctor not found.");
        Map<String, Object> doctor = loadDoctor(rows.get(0).get("id"));
        List<Map<String, Object>> linkedAccounts = jdbc.queryForList("""
                UPDATE staff_accounts SET is_deleted = TRUE, is_active = FALSE
                WHERE doctor_id = ? AND is_deleted = FALSE
                RETURNING id, username
                """, id);
        if (!linkedAccounts.isEmpty()) {
            doctor.put("login_staff_id", linkedAccounts.get(0).get("id"));
            doctor.put("login_username", linkedAccounts.get(0).get("username"));
            doctor.put("login_is_active", false);
            doctor.put("login_is_deleted", true);
        }
        logActivity(text(details.get("admin_username")), "deleted", "doctor", id,
                "Marked doctor " + doctor.get("name") + " deleted.");
        return Map.of("doctor", doctor);
    }

    @GetMapping("/staff")
    public Map<String, Object> staff(@RequestHeader(value = "X-Admin-Session", required = false) String sessionToken) {
        authorize(sessionToken);
        return Map.of("staff", jdbc.queryForList("""
                SELECT s.id, s.username, s.role, s.doctor_id, s.is_active, s.is_deleted,
                       s.created_by, s.created_at, s.last_login_at, s.start_date, s.next_review_date,
                       latest_review.review_date AS last_review_date, latest_review.rating AS last_review_rating,
                       latest_review.notes AS last_review_notes
                FROM staff_accounts s
                LEFT JOIN LATERAL (
                    SELECT review_date, rating, notes FROM staff_reviews
                    WHERE staff_account_id = s.id ORDER BY review_date DESC, id DESC LIMIT 1
                ) latest_review ON TRUE
                ORDER BY s.created_at DESC, s.id DESC
                """));
    }

    @PostMapping("/staff")
    @Transactional
    public ResponseEntity<Map<String, Object>> createStaff(
            @RequestHeader(value = "X-Admin-Session", required = false) String sessionToken,
            @RequestBody(required = false) Map<String, Object> body) {
        authorize(sessionToken);
        Map<String, Object> details = body == null ? Map.of() : body;
        String username = text(details.get("username")).trim();
        String role = text(details.get("role"));
        String password = text(details.get("password"));
        if (!STAFF_ROLES.contains(role)) throw new ApiException(400, "Choose a valid staff role.");
        validateStaffCredentials(username, password);
        String startDate = optionalDate(details.get("start_date"), "start date");
        String nextReviewDate = optionalDate(details.get("next_review_date"), "next review date");
        PasswordRecord record = makePasswordRecord(password);
        try {
            Map<String, Object> staff = jdbc.queryForMap("""
                    INSERT INTO staff_accounts (username, role, password_salt, password_hash, created_by, start_date, next_review_date)
                    VALUES (?, ?, ?, ?, ?, ?::date, ?::date)
                    RETURNING id, username, role, is_active, is_deleted, created_by, created_at, last_login_at, start_date, next_review_date
                    """, username, role, record.salt(), record.hash(), text(details.get("admin_username")), startDate, nextReviewDate);
            logActivity(text(details.get("admin_username")), "created", "staff", staff.get("id"),
                    "Created " + role + " account " + username + ".");
            return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("staff", staff));
        } catch (DataIntegrityViolationException error) {
            throw new ApiException(409, "That username is already in use.");
        }
    }

    @PatchMapping("/staff/{id}")
    @Transactional
    public Map<String, Object> updateStaff(
            @RequestHeader(value = "X-Admin-Session", required = false) String sessionToken,
            @PathVariable long id,
            @RequestBody(required = false) Map<String, Object> body) {
        authorize(sessionToken);
        Map<String, Object> details = body == null ? Map.of() : body;
        if (!(details.get("is_active") instanceof Boolean active)) {
            throw new ApiException(400, "Choose whether the staff account should be active.");
        }
        List<Map<String, Object>> found = jdbc.queryForList(
                "SELECT id, username, role, is_active, is_deleted FROM staff_accounts WHERE id = ?", id);
        if (found.isEmpty()) throw new ApiException(404, "Staff account not found.");
        Map<String, Object> existing = found.get(0);
        if (Boolean.TRUE.equals(existing.get("is_deleted"))) throw new ApiException(404, "Staff account not found.");
        if (!active && "admin".equals(existing.get("role"))
                && text(existing.get("username")).equalsIgnoreCase(text(details.get("admin_username")))) {
            throw new ApiException(400, "You cannot deactivate the administrator account you are using.");
        }
        if (!active && "admin".equals(existing.get("role")) && Boolean.TRUE.equals(existing.get("is_active"))) {
            Integer activeAdmins = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM staff_accounts WHERE role = 'admin' AND is_active = TRUE AND is_deleted = FALSE", Integer.class);
            if (activeAdmins != null && activeAdmins <= 1) throw new ApiException(400, "Keep at least one active staff administrator.");
        }
        Map<String, Object> updated = jdbc.queryForMap("""
                UPDATE staff_accounts SET is_active = ? WHERE id = ? AND is_deleted = FALSE
                RETURNING id, username, role, is_active, is_deleted, created_by, created_at, last_login_at
                """, active, id);
        String username = text(existing.get("username"));
        String role = text(existing.get("role"));
        logActivity(text(details.get("admin_username")), active ? "activated" : "deactivated", "staff", id,
                (active ? "Activated " : "Deactivated ") + role + " account " + username + ".");
        return Map.of("staff", updated);
    }

    @DeleteMapping("/staff/{id}")
    @Transactional
    public Map<String, Object> deleteStaff(
            @RequestHeader(value = "X-Admin-Session", required = false) String sessionToken,
            @PathVariable long id,
            @RequestBody(required = false) Map<String, Object> body) {
        authorize(sessionToken);
        Map<String, Object> details = body == null ? Map.of() : body;
        List<Map<String, Object>> rows = jdbc.queryForList("""
                UPDATE staff_accounts
                SET is_deleted = TRUE, is_active = FALSE
                WHERE id = ? AND is_deleted = FALSE
                  AND (role = 'receptionist' OR (role = 'doctor' AND doctor_id IS NULL))
                RETURNING id, username, role, is_active, is_deleted, created_by, created_at, last_login_at
                """, id);
        if (rows.isEmpty()) throw new ApiException(404, "Doctor or receptionist account not found.");
        Map<String, Object> staff = rows.get(0);
        logActivity(text(details.get("admin_username")), "deleted", "staff", id,
                "Marked " + staff.get("role") + " account " + staff.get("username") + " deleted.");
        return Map.of("staff", staff);
    }

    @PutMapping("/staff/{id}/password")
    @Transactional
    public Map<String, Object> resetPassword(
            @RequestHeader(value = "X-Admin-Session", required = false) String sessionToken,
            @PathVariable long id,
            @RequestBody(required = false) Map<String, Object> body) {
        authorize(sessionToken);
        Map<String, Object> details = body == null ? Map.of() : body;
        String password = text(details.get("password"));
        validatePassword(password);
        PasswordRecord record = makePasswordRecord(password);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                UPDATE staff_accounts SET password_salt = ?, password_hash = ? WHERE id = ? AND is_deleted = FALSE
                RETURNING id, username, role
                """, record.salt(), record.hash(), id);
        if (rows.isEmpty()) throw new ApiException(404, "Staff account not found.");
        Map<String, Object> staff = rows.get(0);
        logActivity(text(details.get("admin_username")), "password-reset", "staff", id,
                "Reset the password for " + staff.get("role") + " account " + staff.get("username") + ".");
        return Map.of("ok", true);
    }

    @GetMapping("/activity")
    public Map<String, Object> activity(@RequestHeader(value = "X-Admin-Session", required = false) String sessionToken) {
        authorize(sessionToken);
        return Map.of("activity", jdbc.queryForList("""
                SELECT id, admin_username, action, target_type, target_id, summary, created_at
                FROM admin_activity ORDER BY created_at DESC, id DESC LIMIT 30
                """));
    }

    @GetMapping("/performance")
    public Map<String, Object> performance(@RequestHeader(value = "X-Admin-Session", required = false) String sessionToken) {
        authorize(sessionToken);
        return Map.of(
                "doctor_workload", jdbc.queryForList("""
                        SELECT d.id, d.name, d.is_deleted,
                               COUNT(DISTINCT a.patient_id) AS patients_seen,
                               COUNT(a.id) AS appointments
                        FROM doctors d
                        LEFT JOIN appointments a ON a.doctor_id = d.id
                            AND a.visit_date BETWEEN CURRENT_DATE - INTERVAL '29 days' AND CURRENT_DATE
                        GROUP BY d.id, d.name, d.is_deleted
                        ORDER BY d.name
                        """),
                "receptionist_activity", jdbc.queryForList("""
                        SELECT s.id, s.username, s.is_deleted,
                               (SELECT COUNT(*) FROM patients p
                                WHERE p.created_by_username = s.username
                                  AND p.created_at >= CURRENT_TIMESTAMP - INTERVAL '30 days') AS patients_registered,
                               (SELECT COUNT(*) FROM appointments a
                                WHERE a.created_by_username = s.username
                                  AND a.created_at >= CURRENT_TIMESTAMP - INTERVAL '30 days') AS bookings_created
                        FROM staff_accounts s
                        WHERE s.role = 'receptionist'
                        ORDER BY s.username
                        """));
    }

    @GetMapping("/doctors/{id}/reviews")
    public Map<String, Object> doctorReviews(
            @RequestHeader(value = "X-Admin-Session", required = false) String sessionToken,
            @PathVariable int id) {
        authorize(sessionToken);
        return Map.of("reviews", reviewsForDoctor(id));
    }

    @PostMapping("/doctors/{id}/reviews")
    @Transactional
    public Map<String, Object> reviewDoctor(
            @RequestHeader(value = "X-Admin-Session", required = false) String sessionToken,
            @PathVariable int id,
            @RequestBody(required = false) Map<String, Object> body) {
        authorize(sessionToken);
        Map<String, Object> details = body == null ? Map.of() : body;
        String reviewer = text(details.get("admin_username"));
        Map<String, Object> review = createReview(id, null, reviewer, details);
        logActivity(reviewer, "reviewed", "doctor", id, "Recorded a review for doctor " + review.get("subject_name") + ".");
        return Map.of("review", review);
    }

    @GetMapping("/staff/{id}/reviews")
    public Map<String, Object> staffReviews(
            @RequestHeader(value = "X-Admin-Session", required = false) String sessionToken,
            @PathVariable long id) {
        authorize(sessionToken);
        return Map.of("reviews", reviewsForStaff(id));
    }

    @PostMapping("/staff/{id}/reviews")
    @Transactional
    public Map<String, Object> reviewStaff(
            @RequestHeader(value = "X-Admin-Session", required = false) String sessionToken,
            @PathVariable long id,
            @RequestBody(required = false) Map<String, Object> body) {
        authorize(sessionToken);
        Map<String, Object> details = body == null ? Map.of() : body;
        String reviewer = text(details.get("admin_username"));
        Map<String, Object> review = createReview(null, id, reviewer, details);
        logActivity(reviewer, "reviewed", "staff", id, "Recorded a review for " + review.get("subject_name") + ".");
        return Map.of("review", review);
    }

    private Map<String, Object> loadDoctor(Object doctorId) {
        return jdbc.queryForMap("""
                SELECT d.id, d.name, d.specialty, d.is_available, d.is_deleted, d.credentials,
                       d.experience_years, d.room_number, d.start_date, d.next_review_date,
                       s.id AS login_staff_id, s.username AS login_username,
                       s.is_active AS login_is_active, s.is_deleted AS login_is_deleted,
                       latest_review.review_date AS last_review_date, latest_review.rating AS last_review_rating,
                       latest_review.notes AS last_review_notes
                FROM doctors d
                LEFT JOIN staff_accounts s ON s.doctor_id = d.id AND s.role = 'doctor'
                LEFT JOIN LATERAL (
                    SELECT review_date, rating, notes FROM staff_reviews
                    WHERE doctor_id = d.id ORDER BY review_date DESC, id DESC LIMIT 1
                ) latest_review ON TRUE
                WHERE d.id = ?
                """, doctorId);
    }

    private void insertDoctorLogin(Object doctorId, String username, String password, String createdBy, String startDate) {
        validateStaffCredentials(username, password);
        PasswordRecord record = makePasswordRecord(password);
        try {
            jdbc.update("""
                    INSERT INTO staff_accounts (username, role, doctor_id, password_salt, password_hash, created_by, start_date)
                    VALUES (?, 'doctor', ?, ?, ?, ?, ?::date)
                    """, username, doctorId, record.salt(), record.hash(), createdBy, startDate);
        } catch (DataIntegrityViolationException error) {
            throw new ApiException(409, "That username is already in use.");
        }
    }

    private List<Map<String, Object>> reviewsForDoctor(int doctorId) {
        if (jdbc.queryForList("SELECT id FROM doctors WHERE id = ?", doctorId).isEmpty()) {
            throw new ApiException(404, "Doctor not found.");
        }
        return jdbc.queryForList("""
                SELECT id, reviewer_username, review_date, rating, notes, created_at
                FROM staff_reviews WHERE doctor_id = ? ORDER BY review_date DESC, id DESC
                """, doctorId);
    }

    private List<Map<String, Object>> reviewsForStaff(long staffId) {
        if (jdbc.queryForList("SELECT id FROM staff_accounts WHERE id = ? AND role = 'receptionist'", staffId).isEmpty()) {
            throw new ApiException(404, "Receptionist account not found.");
        }
        return jdbc.queryForList("""
                SELECT id, reviewer_username, review_date, rating, notes, created_at
                FROM staff_reviews WHERE staff_account_id = ? ORDER BY review_date DESC, id DESC
                """, staffId);
    }

    private Map<String, Object> createReview(Integer doctorId, Long staffId, String reviewer, Map<String, Object> details) {
        Integer rating = optionalInteger(details.get("rating"));
        if (rating == null || rating < 1 || rating > 5) throw new ApiException(400, "Choose a review rating from 1 to 5.");
        String notes = text(details.get("notes")).trim();
        if (notes.isBlank() || notes.length() > 2000) throw new ApiException(400, "Enter review notes up to 2,000 characters.");
        String reviewDate = optionalDate(details.get("review_date"), "review date");
        LocalDate parsedReviewDate = reviewDate == null ? LocalDate.now() : LocalDate.parse(reviewDate);
        if (parsedReviewDate.isAfter(LocalDate.now())) throw new ApiException(400, "A completed review cannot be dated in the future.");
        String startDate = optionalDate(details.get("start_date"), "start date");
        String nextReviewDate = optionalDate(details.get("next_review_date"), "next review date");
        String subjectName;
        if (doctorId != null) {
            List<Map<String, Object>> found = jdbc.queryForList("SELECT name FROM doctors WHERE id = ? AND is_deleted = FALSE", doctorId);
            if (found.isEmpty()) throw new ApiException(404, "Doctor not found.");
            subjectName = text(found.get(0).get("name"));
            jdbc.update("UPDATE doctors SET start_date = ?::date, next_review_date = ?::date WHERE id = ?",
                    startDate, nextReviewDate, doctorId);
        } else {
            List<Map<String, Object>> found = jdbc.queryForList("""
                    SELECT username FROM staff_accounts
                    WHERE id = ? AND role = 'receptionist' AND is_deleted = FALSE
                    """, staffId);
            if (found.isEmpty()) throw new ApiException(404, "Receptionist account not found.");
            subjectName = text(found.get(0).get("username"));
            jdbc.update("UPDATE staff_accounts SET start_date = ?::date, next_review_date = ?::date WHERE id = ?",
                    startDate, nextReviewDate, staffId);
        }
        Map<String, Object> review = jdbc.queryForMap("""
                INSERT INTO staff_reviews (doctor_id, staff_account_id, reviewer_username, review_date, rating, notes)
                VALUES (?, ?, ?, ?::date, ?, ?)
                RETURNING id, reviewer_username, review_date, rating, notes, created_at
                """, doctorId, staffId, reviewer.isBlank() ? "administrator" : reviewer,
                parsedReviewDate.toString(), rating, notes);
        review.put("subject_name", subjectName);
        return review;
    }

    private static void validateStaffCredentials(String username, String password) {
        if (!username.matches("[A-Za-z0-9._-]{3,80}")) {
            throw new ApiException(400, "Use a 3–80 character username with letters, numbers, dot, dash or underscore.");
        }
        validatePassword(password);
    }

    private static String optionalDate(Object value, String label) {
        String date = text(value).trim();
        if (date.isBlank()) return null;
        try {
            return LocalDate.parse(date).toString();
        } catch (DateTimeParseException error) {
            throw new ApiException(400, "Enter a valid " + label + ".");
        }
    }

    private void authorize(String sessionToken) {
        if (sessionToken == null || sessionToken.isBlank()) {
            throw new ApiException(403, "Administrator access is required.");
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(sessionVerifyUrl))
                    .timeout(Duration.ofSeconds(4))
                    .header("X-Session-Token", sessionToken)
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() == 401 || response.statusCode() == 403) {
                throw new ApiException(403, "Administrator access is required.");
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new ApiException(503, "Administrator session could not be verified.");
            }
            JsonNode session = objectMapper.readTree(response.body());
            if (!"admin".equals(session.path("role").asText())) {
                throw new ApiException(403, "Administrator access is required.");
            }
        } catch (ApiException error) {
            throw error;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new ApiException(503, "Administrator session could not be verified.");
        } catch (IOException | IllegalArgumentException error) {
            throw new ApiException(503, "Administrator session could not be verified.");
        }
    }

    private synchronized boolean isLoginThrottled(String loginKey) {
        long now = System.currentTimeMillis();
        ArrayDeque<Long> attempts = failedLogins.get(loginKey);
        if (attempts == null) return false;
        while (!attempts.isEmpty() && now - attempts.peekFirst() >= 15 * 60 * 1000L) attempts.removeFirst();
        if (attempts.isEmpty()) {
            failedLogins.remove(loginKey);
            return false;
        }
        return attempts.size() >= 10;
    }

    private synchronized void recordLoginFailure(String loginKey) {
        ArrayDeque<Long> attempts = failedLogins.computeIfAbsent(loginKey, ignored -> new ArrayDeque<>());
        attempts.addLast(System.currentTimeMillis());
        while (failedLogins.size() > 10_000) {
            Iterator<String> oldest = failedLogins.keySet().iterator();
            if (!oldest.hasNext()) break;
            oldest.next();
            oldest.remove();
        }
    }

    private synchronized void clearLoginFailures(String loginKey) {
        failedLogins.remove(loginKey);
    }

    private void logActivity(String adminUsername, String action, String targetType, Object targetId, String summary) {
        jdbc.update("""
                INSERT INTO admin_activity (admin_username, action, target_type, target_id, summary)
                VALUES (?, ?, ?, ?, ?)
                """, adminUsername.isBlank() ? "administrator" : adminUsername,
                action, targetType, targetId, summary.length() > 240 ? summary.substring(0, 240) : summary);
    }

    private static void validateDoctor(String name, String specialty, String credentials, String roomNumber, Integer experience) {
        if (name.isBlank() || name.length() > 100 || specialty.isBlank() || specialty.length() > 100) {
            throw new ApiException(400, "Enter a doctor name and specialty.");
        }
        if (credentials.length() > 60 || roomNumber.length() > 30) {
            throw new ApiException(400, "Credentials must be 60 characters or fewer and room must be 30 characters or fewer.");
        }
        if (experience != null && (experience < 0 || experience > 80)) {
            throw new ApiException(400, "Experience must be a whole number from 0 to 80.");
        }
    }

    private static Integer optionalInteger(Object value) {
        if (value == null || String.valueOf(value).isBlank()) return null;
        try {
            if (value instanceof Number number) {
                if (number.doubleValue() != number.intValue()) throw new NumberFormatException();
                return number.intValue();
            }
            return Integer.valueOf(String.valueOf(value).trim());
        } catch (NumberFormatException error) {
            throw new ApiException(400, "Experience must be a whole number from 0 to 80.");
        }
    }

    private static boolean booleanValue(Object value, boolean fallback) {
        return value instanceof Boolean bool ? bool : fallback;
    }

    private static Object blankToNull(Object value) {
        return value == null || String.valueOf(value).isBlank() ? null : String.valueOf(value).trim();
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static void validatePassword(String password) {
        if (password.length() < 8 || password.length() > 200) {
            throw new ApiException(400, "Passwords must be at least 8 characters.");
        }
    }

    private PasswordRecord makePasswordRecord(String password) {
        byte[] salt = new byte[18];
        secureRandom.nextBytes(salt);
        String saltHex = HexFormat.of().formatHex(salt);
        return new PasswordRecord(saltHex, deriveHash(password, saltHex));
    }

    private static String deriveHash(String password, String saltHex) {
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), HexFormat.of().parseHex(saltHex), PASSWORD_ITERATIONS,
                PASSWORD_BYTES * 8);
        try {
            byte[] hash = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            return HexFormat.of().formatHex(hash);
        } catch (Exception error) {
            throw new IllegalStateException("Password hashing is unavailable.", error);
        } finally {
            spec.clearPassword();
        }
    }

    private static boolean passwordMatches(String password, String saltHex, String expectedHex) {
        byte[] actual = HexFormat.of().parseHex(deriveHash(password, saltHex));
        byte[] expected = HexFormat.of().parseHex(expectedHex);
        return actual.length == expected.length && MessageDigest.isEqual(actual, expected);
    }

    private record PasswordRecord(String salt, String hash) { }
}
