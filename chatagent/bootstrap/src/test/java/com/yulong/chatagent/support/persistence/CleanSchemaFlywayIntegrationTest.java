package com.yulong.chatagent.support.persistence;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers(disabledWithoutDocker = true)
class CleanSchemaFlywayIntegrationTest {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("postgres:16-alpine"));

    @Test
    void completeMigrationChainBuildsCurrentSchemaFromEmptyPostgres() {
        DataSource dataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Flyway flyway = Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
                .load();

        MigrateResult result = flyway.migrate();
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);

        assertThat(result.success).isTrue();
        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("41");
        assertThat(tableExists(jdbc, "chat_message")).isTrue();
        assertThat(tableExists(jdbc, "t_mq_outbox")).isTrue();
        assertThat(tableExists(jdbc, "knowledge_enrichment_draft")).isTrue();
        assertThat(statusConstraint(jdbc))
                .contains("SUCCESS", "PARTIAL", "BLOCKED", "ERROR");

        // V41 collapses the intent tree to a single current state.
        assertThat(columnExists(jdbc, "agent", "active_intent_version")).isFalse();
        assertThat(columnExists(jdbc, "intent_node", "version")).isFalse();
        assertThat(columnExists(jdbc, "intent_node", "status")).isFalse();
        assertThat(columnExists(jdbc, "intent_node", "aliases")).isTrue();
        assertThat(columnExists(jdbc, "intent_node", "negative_examples")).isTrue();
        assertThat(indexExists(jdbc, "idx_intent_node_agent_version")).isFalse();
        assertThat(indexExists(jdbc, "idx_intent_node_agent_sort")).isTrue();
    }

    private static boolean columnExists(JdbcTemplate jdbc, String tableName, String columnName) {
        Boolean exists = jdbc.queryForObject(
                """
                SELECT EXISTS (
                    SELECT 1 FROM information_schema.columns
                     WHERE table_schema = 'public'
                       AND table_name = ?
                       AND column_name = ?
                )
                """,
                Boolean.class,
                tableName,
                columnName);
        return Boolean.TRUE.equals(exists);
    }

    private static boolean indexExists(JdbcTemplate jdbc, String indexName) {
        Boolean exists = jdbc.queryForObject(
                "SELECT to_regclass('public.' || ?) IS NOT NULL",
                Boolean.class,
                indexName);
        return Boolean.TRUE.equals(exists);
    }

    private static boolean tableExists(JdbcTemplate jdbc, String tableName) {
        Boolean exists = jdbc.queryForObject(
                "SELECT to_regclass('public.' || ?) IS NOT NULL",
                Boolean.class,
                tableName);
        return Boolean.TRUE.equals(exists);
    }

    private static String statusConstraint(JdbcTemplate jdbc) {
        return jdbc.queryForObject(
                """
                SELECT pg_get_constraintdef(oid)
                  FROM pg_constraint
                 WHERE conname = 'ck_t_chat_turn_metric_status'
                """,
                String.class);
    }
}
