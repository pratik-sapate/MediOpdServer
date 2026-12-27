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
    private static final List<String> STAFF_ROLES = List.of("admin", "doctor", "receptionist");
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
                        + "WHERE LOWER(username) = LOWER(?) AND role = ? AND is_active = TRUE",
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
                    (SELECT COUNT(*)::int FROM doctors) AS doctors_total,
                    (SELECT COUNT(*)::int FROM doctors WHERE is_available = TRUE) AS doctors_available,
                    (SELECT COUNT(*)::int FROM staff_accounts WHERE is_active = TRUE) AS active_staff,
                    (SELECT COUNT(*)::int FROM appointments WHERE visit_date = CURRENT_DATE) AS appointments_today,
                    (SELECT COUNT(*)::int FROM patients) AS patients_total
                """);
    }

    @GetMapping("/doctors")
    public Map<String, Object> doctors(@RequestHeader(value = "X-Admin-Session", required = false) String sessionToken) {
        authorize(sessionToken);
        return Map.of("doctors", jdbc.queryForList(
                "SELECT id, name, specialty, is_available, credentials, experience_years, room_number "
                        + "FROM doctors ORDER BY name"));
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
        validateDoctor(name, specialty, credentials, roomNumber, experience);
        try {
            Map<String, Object> doctor = jdbc.queryForMap("""
                    INSERT INTO doctors (name, specialty, is_available, credentials, experience_years, room_number)
                    VALUES (?, ?, ?, ?, ?, ?)
                    RETURNING id, name, specialty, is_available, credentials, experience_years, room_number
                    """, name, specialty, booleanValue(details.get("is_available"), true),
                    blankToNull(credentials), experience, blankToNull(roomNumber));
            logActivity(text(details.get("admin_username")), "created", "doctor", doctor.get("id"),
                    "Added doctor " + name + " (" + specialty + ").");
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
        validateDoctor(name, specialty, credentials, roomNumber, experience);
        if (!(details.get("is_available") instanceof Boolean available)) {
            throw new ApiException(400, "Choose whether the doctor is available.");
        }
        try {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    UPDATE doctors SET name = ?, specialty = ?, is_available = ?, credentials = ?,
                        experience_years = ?, room_number = ?
                    WHERE id = ?
                    RETURNING id, name, specialty, is_available, credentials, experience_years, room_number
                    """, name, specialty, available, blankToNull(credentials), experience,
                    blankToNull(roomNumber), id);
            if (rows.isEmpty()) throw new ApiException(404, "Doctor not found.");
            logActivity(text(details.get("admin_username")), "updated", "doctor", id,
                    "Updated " + name + "; " + (available ? "available" : "unavailable") + ".");
            return Map.of("doctor", rows.get(0));
        } catch (DataIntegrityViolationException error) {
            throw new ApiException(409, "A doctor with this name already exists.");
        }
    }

    @GetMapping("/staff")
    public Map<String, Object> staff(@RequestHeader(value = "X-Admin-Session", required = false) String sessionToken) {
        authorize(sessionToken);
        return Map.of("staff", jdbc.queryForList("""
                SELECT id, username, role, is_active, created_by, created_at, last_login_at
                FROM staff_accounts ORDER BY created_at DESC, id DESC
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
        if (!username.matches("[A-Za-z0-9._-]{3,80}")) {
            throw new ApiException(400, "Use a 3–80 character username with letters, numbers, dot, dash or underscore.");
        }
        if (!STAFF_ROLES.contains(role)) throw new ApiException(400, "Choose a valid staff role.");
        validatePassword(password);
        PasswordRecord record = makePasswordRecord(password);
        try {
            Map<String, Object> staff = jdbc.queryForMap("""
                    INSERT INTO staff_accounts (username, role, password_salt, password_hash, created_by)
                    VALUES (?, ?, ?, ?, ?)
                    RETURNING id, username, role, is_active, created_by, created_at, last_login_at
                    """, username, role, record.salt(), record.hash(), text(details.get("admin_username")));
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
                "SELECT id, username, role, is_active FROM staff_accounts WHERE id = ?", id);
        if (found.isEmpty()) throw new ApiException(404, "Staff account not found.");
        Map<String, Object> existing = found.get(0);
        if (!active && "admin".equals(existing.get("role"))
                && text(existing.get("username")).equalsIgnoreCase(text(details.get("admin_username")))) {
            throw new ApiException(400, "You cannot deactivate the administrator account you are using.");
        }
        if (!active && "admin".equals(existing.get("role")) && Boolean.TRUE.equals(existing.get("is_active"))) {
            Integer activeAdmins = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM staff_accounts WHERE role = 'admin' AND is_active = TRUE", Integer.class);
            if (activeAdmins != null && activeAdmins <= 1) throw new ApiException(400, "Keep at least one active staff administrator.");
        }
        Map<String, Object> updated = jdbc.queryForMap("""
                UPDATE staff_accounts SET is_active = ? WHERE id = ?
                RETURNING id, username, role, is_active, created_by, created_at, last_login_at
                """, active, id);
        String username = text(existing.get("username"));
        String role = text(existing.get("role"));
        logActivity(text(details.get("admin_username")), active ? "activated" : "deactivated", "staff", id,
                (active ? "Activated " : "Deactivated ") + role + " account " + username + ".");
        return Map.of("staff", updated);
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
                UPDATE staff_accounts SET password_salt = ?, password_hash = ? WHERE id = ?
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
