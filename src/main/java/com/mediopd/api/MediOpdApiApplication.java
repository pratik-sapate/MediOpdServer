package com.mediopd.api;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
public class MediOpdApiApplication {
    static final String DEFAULT_LOCAL_SESSION_VERIFY_URL = "http://localhost:3000/auth/verify-session";
    static final String DEFAULT_RENDER_SESSION_VERIFY_URL = "https://medicore-public-demo.onrender.com/auth/verify-session";

    public static void main(String[] args) {
        loadDotEnv();
        SpringApplication.run(MediOpdApiApplication.class, args);
    }

    static String resolveSessionVerifyUrl(String configuredUrl) {
        String trimmed = configuredUrl == null ? "" : configuredUrl.trim();
        if (!trimmed.isEmpty()) {
            return trimmed;
        }
        if ("true".equalsIgnoreCase(System.getenv("RENDER"))) {
            return DEFAULT_RENDER_SESSION_VERIFY_URL;
        }
        return DEFAULT_LOCAL_SESSION_VERIFY_URL;
    }

    private static void loadDotEnv() {
        Path envFile = Path.of(".env");
        if (!Files.isRegularFile(envFile)) {
            return;
        }
        try {
            for (String sourceLine : Files.readAllLines(envFile, StandardCharsets.UTF_8)) {
                String line = sourceLine.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                if (line.startsWith("export ")) {
                    line = line.substring("export ".length()).trim();
                }
                int separator = line.indexOf('=');
                if (separator < 1) {
                    continue;
                }
                String key = line.substring(0, separator).trim();
                String value = line.substring(separator + 1).trim();
                if (value.length() >= 2 && ((value.startsWith("\"") && value.endsWith("\""))
                        || (value.startsWith("'") && value.endsWith("'")))) {
                    value = value.substring(1, value.length() - 1);
                }
                if (System.getenv(key) == null && System.getProperty(key) == null) {
                    System.setProperty(key, value);
                }
            }
        } catch (IOException error) {
            throw new IllegalStateException("Could not read .env configuration file.", error);
        }
    }

    @Bean
    DataSource dataSource(
            @Value("${DATABASE_URL:}") String databaseUrl,
            @Value("${DATABASE_USERNAME:}") String databaseUsername,
            @Value("${DATABASE_PASSWORD:}") String databasePassword) {
        if (databaseUrl.isBlank()) {
            throw new IllegalStateException("DATABASE_URL is missing. Configure it in the service environment.");
        }

        HikariConfig config = new HikariConfig();
        if (databaseUrl.startsWith("jdbc:postgresql:")) {
            config.setJdbcUrl(databaseUrl);
        } else {
            URI uri = URI.create(databaseUrl);
            String scheme = uri.getScheme();
            if (!"postgres".equalsIgnoreCase(scheme) && !"postgresql".equalsIgnoreCase(scheme)) {
                throw new IllegalStateException("DATABASE_URL must use a PostgreSQL URL.");
            }

            String authority = uri.getRawAuthority();
            String rawUserInfo = uri.getRawUserInfo();
            if (rawUserInfo != null) {
                authority = authority.substring(authority.lastIndexOf('@') + 1);
                String[] credentials = rawUserInfo.split(":", 2);
                if (databaseUsername.isBlank()) {
                    config.setUsername(decode(credentials[0]));
                }
                if (credentials.length > 1 && databasePassword.isBlank()) {
                    config.setPassword(decode(credentials[1]));
                }
            }

            String query = uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery();
            config.setJdbcUrl("jdbc:postgresql://" + authority + uri.getRawPath() + query);
        }

        if (!databaseUsername.isBlank()) {
            config.setUsername(databaseUsername);
        }
        if (!databasePassword.isBlank()) {
            config.setPassword(databasePassword);
        }
        config.setMaximumPoolSize(10);
        config.setPoolName("mediopd-postgres-pool");
        return new HikariDataSource(config);
    }

    private static String decode(String value) {
        return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
    }
}
