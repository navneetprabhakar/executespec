package com.navneet.executespec.config.datasource;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import org.aspectj.lang.ProceedingJoinPoint;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class TenantConnectionInterceptorTest {
  @Test
  void doNotContinueOnMissingConfirmation() throws Throwable {
    var db = mock(JdbcTemplate.class);
    var target = mock(ProceedingJoinPoint.class);
    var interceptor = new TenantConnectionInterceptor(db);
    try {
      TransactionSynchronizationManager.setActualTransactionActive(true);
      TenantContext.setCurrentOrgId("fixture");
      assertThatThrownBy(() -> interceptor.setTenantVariable(target))
          .isInstanceOf(IllegalStateException.class);
      verify(target, never()).proceed();
    } finally {
      TenantContext.clear();
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
  }
}
