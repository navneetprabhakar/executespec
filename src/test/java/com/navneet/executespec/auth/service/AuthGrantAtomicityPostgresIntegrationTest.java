package com.navneet.executespec.auth.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;

import javax.sql.DataSource;

import jakarta.persistence.EntityManagerFactory;

import com.navneet.executespec.auth.entity.*;
import com.navneet.executespec.auth.repository.*;
import com.navneet.executespec.auth.security.JwtUtil;
import com.navneet.executespec.config.featureflag.FeatureFlagService;
import com.navneet.executespec.crypto.SimpleKeyEncryptionService;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.annotation.*;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.hibernate5.SpringBeanContainer;
import org.springframework.orm.jpa.*;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Actual auth service proxy, repositories and PostgreSQL. Isolated entity-generated schema;
 * external mail/audit/billing are mocked. This does not qualify the whole migration chain.
 */
@Tag("integration")
class AuthGrantAtomicityPostgresIntegrationTest {
  static AnnotationConfigApplicationContext spring;
  static DriverManagerDataSource admin;
  static DataSource dataSource;
  static PostgreSQLContainer<?> container;
  static String schema;
  static JdbcTemplate jdbc;
  static AppUserRepository users;
  static EmailTokenRepository tokens;
  static RefreshTokenBlocklistRepository grants;
  static AuthService auth;
  static JwtUtil jwt;
  static ActivityAuditService audit;
  static TransactionTemplate transactions;

  @BeforeAll
  static void start() {
    String url = System.getProperty("repair.postgres.url");
    String user = System.getProperty("repair.postgres.user", "test");
    String password = System.getProperty("repair.postgres.password", "test");
    if (url == null) {
      container = new PostgreSQLContainer<>("postgres:16-alpine");
      container.start();
      url = container.getJdbcUrl();
      user = container.getUsername();
      password = container.getPassword();
    }
    admin = new DriverManagerDataSource(url, user, password);
    schema = "auth_grants_" + UUID.randomUUID().toString().replace("-", "");
    new JdbcTemplate(admin).execute("CREATE SCHEMA " + schema);
    dataSource =
        new DriverManagerDataSource(
            url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema, user, password);
    jdbc = new JdbcTemplate(dataSource);
    spring = new AnnotationConfigApplicationContext(Config.class);
    auth = spring.getBean(AuthService.class);
    jwt = spring.getBean(JwtUtil.class);
    audit =
        org.springframework.test.util.AopTestUtils.getUltimateTargetObject(
            spring.getBean(ActivityAuditService.class));
    users = spring.getBean(AppUserRepository.class);
    tokens = spring.getBean(EmailTokenRepository.class);
    grants = spring.getBean(RefreshTokenBlocklistRepository.class);
    transactions = new TransactionTemplate(spring.getBean(JpaTransactionManager.class));
  }

  @AfterAll
  static void stop() {
    if (spring != null) spring.close();
    if (admin != null && schema != null)
      new JdbcTemplate(admin).execute("DROP SCHEMA " + schema + " CASCADE");
    if (container != null) container.stop();
  }

  @BeforeEach
  void seed() {
    reset(audit);
    jdbc.execute("TRUNCATE app_user, email_token, refresh_token_blocklist CASCADE");
    transactions.executeWithoutResult(
        ignored ->
            users.saveAndFlush(
                AppUser.builder()
                    .id("user-1")
                    .email("owner@example.test")
                    .firstName("Synthetic")
                    .status("ACTIVE")
                    .build()));
  }

  private String refresh() {
    return jwt.generateRefreshToken(users.findById("user-1").orElseThrow());
  }

  @Test
  void concurrentRefreshConsumesGrantExactlyOnce() throws Exception {
    String old = refresh();
    CountDownLatch start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      Callable<AuthService.RefreshSession> attempt =
          () -> {
            start.await(5, TimeUnit.SECONDS);
            try {
              return auth.rotateRefreshToken(old);
            } catch (ResponseStatusException denied) {
              assertThat(denied.getStatusCode().value()).isEqualTo(401);
              return null;
            }
          };
      var a = pool.submit(attempt);
      var b = pool.submit(attempt);
      start.countDown();
      var first = a.get(10, TimeUnit.SECONDS);
      var second = b.get(10, TimeUnit.SECONDS);
      assertThat((first == null ? 0 : 1) + (second == null ? 0 : 1)).isEqualTo(1);
      var winner = first != null ? first : second;
      assertThat(jwt.isRefreshTokenValid(winner.refreshToken())).isTrue();
      assertThat(jwt.isAccessTokenValid(winner.loginResponse().accessToken(), null)).isTrue();
      assertThat(grants.count()).isEqualTo(1);
    }
  }

  @Test
  void logoutInvalidatesRotatedCredentialsAndRefusesFurtherRotation() {
    String old = refresh();
    var rotated = auth.rotateRefreshToken(old);
    auth.logout(old);
    var epoch = users.findById("user-1").orElseThrow().getTokenInvalidatedAt();
    assertThat(jwt.isRefreshTokenValid(rotated.refreshToken(), epoch)).isFalse();
    assertThat(jwt.isAccessTokenValid(rotated.loginResponse().accessToken(), epoch)).isFalse();
    assertThatThrownBy(() -> auth.rotateRefreshToken(rotated.refreshToken()))
        .isInstanceOf(ResponseStatusException.class);
  }

  private void verification() {
    jdbc.update("UPDATE app_user SET status='PENDING_VERIFICATION' WHERE id='user-1'");
    transactions.executeWithoutResult(
        ignored ->
            tokens.saveAndFlush(
                EmailToken.builder()
                    .id("verify-1")
                    .userId("user-1")
                    .token(AuthService.hashCapabilityToken("synthetic-verification"))
                    .type("EMAIL_VERIFICATION")
                    .expiresAt(Instant.now().plusSeconds(60))
                    .build()));
  }

  @Test
  void verificationClaimRollsBackWithFailedAccountActivation() {
    verification();
    doThrow(new IllegalStateException("synthetic audit failure")).when(audit).record(any());
    assertThatThrownBy(() -> auth.verifyEmail("synthetic-verification"))
        .isInstanceOf(IllegalStateException.class);
    assertThat(tokens.findById("verify-1").orElseThrow().getUsedAt()).isNull();
    assertThat(users.findById("user-1").orElseThrow().getStatus())
        .isEqualTo("PENDING_VERIFICATION");
    reset(audit);
    auth.verifyEmail("synthetic-verification");
    assertThat(tokens.findById("verify-1").orElseThrow().getUsedAt()).isNotNull();
    assertThat(users.findById("user-1").orElseThrow().getStatus()).isEqualTo("ACTIVE");
  }

  @Test
  void concurrentVerificationActivatesOnlyOnce() throws Exception {
    verification();
    CountDownLatch start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      Callable<Boolean> attempt =
          () -> {
            start.await(5, TimeUnit.SECONDS);
            try {
              auth.verifyEmail("synthetic-verification");
              return true;
            } catch (ResponseStatusException denied) {
              assertThat(denied.getStatusCode().value()).isEqualTo(400);
              return false;
            }
          };
      var a = pool.submit(attempt);
      var b = pool.submit(attempt);
      start.countDown();
      assertThat((a.get(10, TimeUnit.SECONDS) ? 1 : 0) + (b.get(10, TimeUnit.SECONDS) ? 1 : 0))
          .isEqualTo(1);
    }
    verify(audit, times(1)).record(any());
  }

  @Test
  void verificationCannotReactivateSuspendedAccount() {
    verification();
    jdbc.update("UPDATE app_user SET status='SUSPENDED' WHERE id='user-1'");
    assertThatThrownBy(() -> auth.verifyEmail("synthetic-verification"))
        .isInstanceOf(ResponseStatusException.class);
    assertThat(users.findById("user-1").orElseThrow().getStatus()).isEqualTo("SUSPENDED");
    assertThat(tokens.findById("verify-1").orElseThrow().getUsedAt()).isNull();
  }

  @Configuration
  @EnableTransactionManagement(proxyTargetClass = true)
  static class Config {
    @Bean
    SimpleKeyEncryptionService encryptionService() {
      return mock(SimpleKeyEncryptionService.class);
    }

    @Bean
    LocalContainerEntityManagerFactoryBean entityManagerFactory(
        ConfigurableListableBeanFactory beans) {
      var factory = new LocalContainerEntityManagerFactoryBean();
      factory.setDataSource(dataSource);
      factory.setManagedTypes(
          PersistenceManagedTypes.of(
              AppUser.class.getName(),
              EmailToken.class.getName(),
              RefreshTokenBlocklist.class.getName()));
      factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
      factory.setJpaPropertyMap(
          Map.of(
              "hibernate.hbm2ddl.auto",
              "create",
              "hibernate.physical_naming_strategy",
              "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy",
              "hibernate.resource.beans.container",
              new SpringBeanContainer(beans)));
      return factory;
    }

    @Bean
    JpaTransactionManager transactionManager(EntityManagerFactory factory) {
      return new JpaTransactionManager(factory);
    }

    <T> T repository(EntityManagerFactory factory, Class<T> type) {
      return new JpaRepositoryFactory(SharedEntityManagerCreator.createSharedEntityManager(factory))
          .getRepository(type);
    }

    @Bean
    AppUserRepository users(EntityManagerFactory factory) {
      return repository(factory, AppUserRepository.class);
    }

    @Bean
    EmailTokenRepository tokens(EntityManagerFactory factory) {
      return repository(factory, EmailTokenRepository.class);
    }

    @Bean
    RefreshTokenBlocklistRepository grants(EntityManagerFactory factory) {
      return repository(factory, RefreshTokenBlocklistRepository.class);
    }

    @Bean
    JwtUtil jwt() {
      return new JwtUtil(
          "synthetic-auth-grant-fixture-secret-at-least-32-bytes",
          60,
          7,
          com.navneet.executespec.support.TestObjectProviders.of(mock(FeatureFlagService.class)));
    }

    @Bean
    ActivityAuditService audit() {
      return mock(ActivityAuditService.class);
    }

    @Bean
    AuthService auth(
        AppUserRepository users,
        EmailTokenRepository tokens,
        RefreshTokenBlocklistRepository grants,
        JwtUtil jwt,
        ActivityAuditService audit) {
      return new AuthService(
          users,
          tokens,
          grants,
          mock(OrgMemberRepository.class),
          mock(org.springframework.security.crypto.password.PasswordEncoder.class),
          jwt,
          mock(org.springframework.security.authentication.AuthenticationManager.class),
          mock(MailService.class),
          audit,
          mock(com.navneet.executespec.billing.repository.BillingPlanRepository.class),
          mock(com.navneet.executespec.billing.repository.BillingSubscriptionRepository.class),
          mock(com.navneet.executespec.analytics.EventTrackingService.class),
          mock(com.navneet.executespec.referral.ReferralService.class),
          mock(OrgService.class),
          mock(TierEnforcementService.class));
    }
  }
}
