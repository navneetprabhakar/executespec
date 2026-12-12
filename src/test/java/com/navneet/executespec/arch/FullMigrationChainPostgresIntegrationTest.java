package com.navneet.executespec.arch;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

/** Applies the actual complete migration chain in a disposable database, without application IO. */
@Tag("integration")
class FullMigrationChainPostgresIntegrationTest {
  @Test
  void completeChainMigratesAndValidatesThroughPublicationRepair() {
    String url = System.getProperty("repair.postgres.url");
    String user = System.getProperty("repair.postgres.user", "test");
    String password = System.getProperty("repair.postgres.password", "test");
    PostgreSQLContainer<?> container = null;
    if (url == null) {
      container = new PostgreSQLContainer<>("pgvector/pgvector:pg16");
      container.start();
      url = container.getJdbcUrl();
      user = container.getUsername();
      password = container.getPassword();
    }
    String database = "repair_chain_" + UUID.randomUUID().toString().replace("-", "");
    JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
    boolean created = false;
    try {
      admin.execute("CREATE DATABASE " + database);
      created = true;
      String base = url.split("\\?", 2)[0];
      String isolatedUrl = base.substring(0, base.lastIndexOf('/') + 1) + database;
      Flyway flyway =
          Flyway.configure()
              .dataSource(isolatedUrl, user, password)
              .locations("classpath:db/migration")
              .load();
      assertThat(flyway.migrate().migrationsExecuted).isEqualTo(408);
      flyway.validate();
      assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("422");
      assertThat(flyway.migrate().migrationsExecuted).isZero();
    } finally {
      if (created) admin.execute("DROP DATABASE " + database + " WITH (FORCE)");
      if (container != null) container.stop();
    }
  }
}
