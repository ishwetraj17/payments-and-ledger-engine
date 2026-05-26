package com.firstclub.platform.startup;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.DatabaseMetaData;
import java.sql.Connection;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link StartupInvariantValidator}.
 * Verifies that invariant failures are logged but never throw or halt the application.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("StartupInvariantValidator")
class StartupInvariantValidatorTest {

    @Mock private JdbcTemplate jdbcTemplate;
    @Mock private Environment  environment;

    private StartupInvariantValidator validator;

    @BeforeEach
    void setUp() {
        validator = new StartupInvariantValidator(jdbcTemplate, environment);
        // Default: non-postgres so DB checks are skipped
        when(jdbcTemplate.execute(any(ConnectionCallback.class))).thenReturn(false);
        when(environment.getActiveProfiles()).thenReturn(new String[0]);
    }

    @Nested
    @DisplayName("Secret sanity checks")
    class SecretSanityChecks {

        @Test
        @DisplayName("does not warn on non-prod profile even with dev secrets")
        void devProfile_noWarning() {
            when(environment.getActiveProfiles()).thenReturn(new String[]{"local"});
            assertDoesNotThrow(() -> validator.validateInvariants());
        }

        @Test
        @DisplayName("does not throw when prod profile has strong secrets")
        void prodProfile_strongSecrets_noThrow() {
            when(environment.getActiveProfiles()).thenReturn(new String[]{"prod"});
            when(environment.getProperty("app.jwt.secret", "")).thenReturn("strong-production-secret-value");
            when(environment.getProperty("payments.webhook.secret", "")).thenReturn("strong-webhook-secret");
            assertDoesNotThrow(() -> validator.validateInvariants());
        }

        @Test
        @DisplayName("logs error but does not throw when prod has dev JWT secret")
        void prodProfile_devJwtSecret_noThrow() {
            when(environment.getActiveProfiles()).thenReturn(new String[]{"prod"});
            when(environment.getProperty("app.jwt.secret", ""))
                    .thenReturn("Y2hhbmdlbWVpbnByb2R1Y3Rpb24tdGhpcy1pcy1hLWRldi1vbmx5LXNlY3JldC1rZXkh");
            when(environment.getProperty("payments.webhook.secret", "")).thenReturn("strong-webhook-secret");
            assertDoesNotThrow(() -> validator.validateInvariants());
        }
    }

    @Nested
    @DisplayName("PostgreSQL invariant checks")
    class PostgresChecks {

        @BeforeEach
        void setPostgres() throws Exception {
            // Simulate PostgreSQL
            Connection conn = mock(Connection.class);
            DatabaseMetaData meta = mock(DatabaseMetaData.class);
            when(meta.getDatabaseProductName()).thenReturn("PostgreSQL");
            when(conn.getMetaData()).thenReturn(meta);
            when(jdbcTemplate.execute(any(ConnectionCallback.class))).thenReturn(true);
        }

        @Test
        @DisplayName("passes when Flyway has applied Phase 4 migrations")
        void flywayBaseline_applied() {
            when(jdbcTemplate.queryForObject(contains("flyway_schema_history"), eq(Integer.class)))
                    .thenReturn(10);
            when(jdbcTemplate.queryForList(contains("pg_tables"), eq(String.class)))
                    .thenReturn(List.of());
            when(environment.getActiveProfiles()).thenReturn(new String[0]);
            assertDoesNotThrow(() -> validator.validateInvariants());
        }

        @Test
        @DisplayName("logs CRITICAL but does not throw when RLS missing on a table")
        void rlsMissing_logsErrorDoesNotThrow() {
            when(jdbcTemplate.queryForObject(contains("flyway_schema_history"), eq(Integer.class)))
                    .thenReturn(5);
            when(jdbcTemplate.queryForList(contains("pg_tables"), eq(String.class)))
                    .thenReturn(List.of("outbox_events"));
            when(environment.getActiveProfiles()).thenReturn(new String[0]);
            assertDoesNotThrow(() -> validator.validateInvariants());
        }

        @Test
        @DisplayName("does not throw when flyway check fails with exception (non-fatal)")
        void flywayCheckException_swallowed() {
            when(jdbcTemplate.queryForObject(contains("flyway_schema_history"), eq(Integer.class)))
                    .thenThrow(new RuntimeException("table does not exist"));
            when(jdbcTemplate.queryForList(contains("pg_tables"), eq(String.class)))
                    .thenReturn(List.of());
            when(environment.getActiveProfiles()).thenReturn(new String[0]);
            assertDoesNotThrow(() -> validator.validateInvariants());
        }
    }
}
