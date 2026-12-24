package com.mediopd.api;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ClinicController {
    private static final Logger LOGGER = LoggerFactory.getLogger(ClinicController.class);
    private static final String READ_ONLY_MESSAGE =
            "This public demo is read-only. Changes were not saved. Please do not enter real patient information.";
    private final ClinicRepository clinic;
    private final boolean readOnlyDemo;
    private final boolean debug;

    public ClinicController(
            ClinicRepository clinic,
            @Value("${DEMO_READ_ONLY:false}") boolean readOnlyDemo,
            @Value("${FASTAPI_DEBUG:${FLASK_DEBUG:false}}") boolean debug) {
        this.clinic = clinic;
        this.readOnlyDemo = readOnlyDemo;
        this.debug = debug;
    }

    @RequestMapping(path = "/", method = {RequestMethod.GET, RequestMethod.HEAD})
    public Map<String, Object> root() {
        return Map.of("message", "MediOPD Care API is running");
    }

    @RequestMapping(path = "/api/health", method = {RequestMethod.GET, RequestMethod.HEAD})
    public Map<String, Object> health() {
        return Map.of("message", "Python API is ready");
    }

    @GetMapping("/api/dashboard")
    public Map<String, Object> dashboard() {
        return clinic.getDashboard();
    }

    @GetMapping("/api/doctors")
    public List<Map<String, Object>> doctors() {
        return clinic.getDoctors();
    }

    @GetMapping("/api/availability")
    public List<Map<String, Object>> availability(
            @RequestParam(name = "department", required = false) String department,
            @RequestParam(name = "visit_date", required = false) String visitDate) {
        String selectedDepartment = department == null ? "All" : department;
        if (visitDate != null && !visitDate.isEmpty()) {
            parseDate(visitDate, "Use a valid date.");
        }
        return clinic.getAvailability(selectedDepartment, visitDate);
    }

    @GetMapping("/api/patients")
    public List<Map<String, Object>> patients(@RequestParam(name = "search", required = false) String search) {
        return clinic.getPatients(search == null ? "" : search);
    }

    @PostMapping("/api/patients")
    public ResponseEntity<Map<String, Object>> registerPatient(
            @RequestBody(required = false) Map<String, Object> request) {
        requireWriteAccess();
        Map<String, Object> details = bodyOrEmpty(request);
        for (String field : List.of("name", "phone", "age", "gender")) {
            Object value = details.get(field);
            if (value == null || String.valueOf(value).trim().isEmpty()) {
                throw new ApiException(400, "Please fill in the name, phone, age and gender.");
            }
        }

        BigInteger ageValue;
        try {
            ageValue = integerValue(details.get("age"));
        } catch (RuntimeException error) {
            throw new ApiException(400, "Age must be a whole number.");
        }
        if (ageValue.compareTo(BigInteger.ZERO) < 0 || ageValue.compareTo(BigInteger.valueOf(130)) > 0) {
            throw new ApiException(400, "Enter an age between 0 and 130.");
        }

        String gender = String.valueOf(details.get("gender"));
        if (!List.of("Female", "Male", "Other", "Prefer not to say").contains(gender)) {
            throw new ApiException(400, "Please choose a gender from the list.");
        }
        details.put("age", ageValue.intValue());

        try {
            return ResponseEntity.status(HttpStatus.CREATED).body(clinic.registerPatient(details));
        } catch (IllegalArgumentException error) {
            throw new ApiException(409, error.getMessage());
        }
    }

    @GetMapping("/api/patients/{patient_id}/history")
    public Map<String, Object> patientHistory(@PathVariable("patient_id") int patientId) {
        Map<String, Object> history = clinic.getPatientHistory(patientId);
        if (history == null) {
            throw new ApiException(404, "Patient was not found.");
        }
        return history;
    }

    @GetMapping("/api/follow-ups")
    public List<Map<String, Object>> followUps() {
        return clinic.getFollowUps();
    }

    @PostMapping("/api/follow-ups")
    public ResponseEntity<Map<String, Object>> createFollowUp(
            @RequestBody(required = false) Map<String, Object> request) {
        requireWriteAccess();
        Map<String, Object> details = bodyOrEmpty(request);
        if (missing(details, "patient_id", "doctor_id", "due_date", "due_time")) {
            throw new ApiException(400, "Choose a patient, doctor, follow-up date and time.");
        }
        validateNotPastDate(details.get("due_date"), "Follow-up date", "Choose a valid follow-up date.");

        try {
            details.put("patient_id", integerValue(details.get("patient_id")).intValueExact());
            details.put("doctor_id", integerValue(details.get("doctor_id")).intValueExact());
            return ResponseEntity.status(HttpStatus.CREATED).body(clinic.createFollowUp(details));
        } catch (IllegalArgumentException error) {
            throw new ApiException(400, error.getMessage());
        } catch (ArithmeticException error) {
            throw new ApiException(400, "Choose a patient and doctor from the list.");
        }
    }

    @PutMapping("/api/follow-ups/{follow_up_id}")
    public Map<String, Object> updateFollowUp(
            @PathVariable("follow_up_id") int followUpId,
            @RequestBody(required = false) Map<String, Object> request) {
        requireWriteAccess();
        Map<String, Object> details = bodyOrEmpty(request);
        if (missing(details, "doctor_id", "due_date", "due_time")) {
            throw new ApiException(400, "Choose a doctor, follow-up date and time.");
        }
        validateNotPastDate(details.get("due_date"), "Follow-up date", "Choose a valid follow-up date.");

        try {
            details.put("doctor_id", integerValue(details.get("doctor_id")).intValueExact());
            Map<String, Object> followUp = clinic.updateFollowUp(followUpId, details);
            if (followUp == null) {
                throw new ApiException(404, "Follow-up was not found.");
            }
            return followUp;
        } catch (IllegalArgumentException error) {
            throw new ApiException(400, error.getMessage());
        } catch (ArithmeticException error) {
            throw new ApiException(400, "Choose a doctor from the list.");
        }
    }

    @PostMapping("/api/appointments")
    public ResponseEntity<Map<String, Object>> bookAppointment(
            @RequestBody(required = false) Map<String, Object> request) {
        requireWriteAccess();
        Map<String, Object> details = bodyOrEmpty(request);
        if (missing(details, "patient_name", "phone", "doctor_id", "appointment_time")) {
            throw new ApiException(400, "Please fill in the patient name, phone, doctor and time.");
        }

        Object appointmentDate = details.get("appointment_date");
        if (truthy(appointmentDate)) {
            validateNotPastDate(appointmentDate, "Appointment date", "Choose a valid appointment date.");
        }
        Object mode = details.getOrDefault("mode", "In-Person OPD");
        if (!(mode instanceof String modeName)
                || !List.of("In-Person OPD", "Teleconsultation").contains(modeName)) {
            throw new ApiException(400, "Choose a valid appointment mode.");
        }

        try {
            return ResponseEntity.status(HttpStatus.CREATED).body(clinic.bookAppointment(details));
        } catch (IllegalArgumentException error) {
            throw new ApiException(400, error.getMessage());
        } catch (Exception error) {
            LOGGER.error("Could not book appointment", error);
            String message = debug
                    ? (error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage())
                    : "Could not save the appointment. Please try again.";
            throw new ApiException(500, message);
        }
    }

    private void requireWriteAccess() {
        if (readOnlyDemo) {
            throw new ApiException(403, READ_ONLY_MESSAGE);
        }
    }

    private static Map<String, Object> bodyOrEmpty(Map<String, Object> request) {
        return request == null ? new LinkedHashMap<>() : new LinkedHashMap<>(request);
    }

    private static boolean missing(Map<String, Object> details, String... fields) {
        for (String field : fields) {
            if (!truthy(details.get(field))) {
                return true;
            }
        }
        return false;
    }

    private static boolean truthy(Object value) {
        if (value == null) return false;
        if (value instanceof Boolean bool) return bool;
        if (value instanceof Number number) return number.doubleValue() != 0.0;
        if (value instanceof String string) return !string.isEmpty();
        if (value instanceof Collection<?> collection) return !collection.isEmpty();
        if (value instanceof Map<?, ?> map) return !map.isEmpty();
        return true;
    }

    private static BigInteger integerValue(Object value) {
        if (value instanceof Boolean bool) {
            return bool ? BigInteger.ONE : BigInteger.ZERO;
        }
        if (value instanceof Number number) {
            return new BigDecimal(number.toString()).toBigInteger();
        }
        return new BigInteger(String.valueOf(value).trim());
    }

    private static LocalDate parseDate(Object value, String invalidMessage) {
        try {
            return LocalDate.parse(String.valueOf(value));
        } catch (DateTimeParseException error) {
            throw new ApiException(400, invalidMessage);
        }
    }

    private static void validateNotPastDate(Object value, String fieldName, String invalidMessage) {
        LocalDate parsedDate = parseDate(value, invalidMessage);
        if (parsedDate.isBefore(LocalDate.now())) {
            throw new ApiException(400, fieldName + " cannot be in the past.");
        }
    }
}
