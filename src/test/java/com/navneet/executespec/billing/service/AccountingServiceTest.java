package com.navneet.executespec.billing.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;

import com.navneet.executespec.billing.entity.Invoice;
import com.navneet.executespec.billing.repository.AccountingEntryRepository;
import com.navneet.executespec.billing.repository.InvoiceRepository;

import org.junit.jupiter.api.Test;

class AccountingServiceTest {

  private final InvoiceRepository invoiceRepo = mock(InvoiceRepository.class);
  private final AccountingService service =
      new AccountingService(mock(AccountingEntryRepository.class), invoiceRepo);

  @Test
  void exportGstr1HandlesLegacyInvoicesWithNullGstRates() {
    Invoice invoice =
        Invoice.builder()
            .invoiceNumber("INV-1")
            .invoiceDate(LocalDate.of(2026, 4, 10))
            .invoiceType("SUBSCRIPTION")
            .buyerName("Buyer")
            .placeOfSupply("KA")
            .subtotal(10000)
            .cgstAmount(0)
            .sgstAmount(0)
            .igstAmount(0)
            .totalTax(0)
            .totalAmount(10000)
            .sacCode("998314")
            .status("PAID")
            .build();
    invoice.setCgstRate(null);
    invoice.setSgstRate(null);
    invoice.setIgstRate(null);
    when(invoiceRepo.findAll()).thenReturn(List.of(invoice));

    String csv = new String(service.exportGstr1("2627", 1), StandardCharsets.UTF_8);

    assertThat(csv).contains("INV-1");
    assertThat(csv).contains(",0.00,0.00,0.00,");
  }

  @Test
  void creditNotesReduceTaxAndJournalTotals() {
    var entries = mock(AccountingEntryRepository.class);
    var books = new AccountingService(entries, invoiceRepo);
    var date = LocalDate.of(2026, 4, 10);
    when(entries.sumByAccountAndType("BANK", "DEBIT", date, date)).thenReturn(118L);
    when(entries.sumByAccountAndType("BANK", "CREDIT", date, date)).thenReturn(59L);
    when(entries.sumByAccountAndType("REVENUE", "CREDIT", date, date)).thenReturn(100L);
    when(entries.sumByAccountAndType("REVENUE", "DEBIT", date, date)).thenReturn(50L);
    var net = books.getRevenueMetrics(date, date);
    assertThat(net.totalRevenue()).isEqualTo(50L);
    assertThat(net.totalCollections()).isEqualTo(59L);
    when(invoiceRepo.findAll())
        .thenReturn(
            List.of(
                Invoice.builder().invoiceDate(date).status("PAID").igstAmount(18).build(),
                Invoice.builder()
                    .invoiceDate(date)
                    .status("ISSUED")
                    .invoiceType("CREDIT_NOTE")
                    .igstAmount(9)
                    .build()));
    assertThat(books.getGstSummary("2627", 1).totalGst()).isEqualTo(9);
  }

  @Test
  void unbalancedVoidCannotWrite() {
    var entries = mock(AccountingEntryRepository.class);
    var books = new AccountingService(entries, invoiceRepo);
    var invoice = Invoice.builder().id(java.util.UUID.randomUUID()).build();
    when(entries.findByInvoiceId(invoice.getId()))
        .thenReturn(
            List.of(
                com.navneet.executespec.billing.entity.AccountingEntry.builder()
                    .account("BANK")
                    .amount(99L)
                    .entryType("DEBIT")
                    .build()));
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> books.reverseForVoid(invoice))
        .hasMessageContaining("Unbalanced");
    org.mockito.Mockito.verify(entries, org.mockito.Mockito.never())
        .saveAll(org.mockito.ArgumentMatchers.any());
  }
}
