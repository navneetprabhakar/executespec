package com.navneet.executespec.billing.gateway;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.navneet.executespec.billing.client.RazorpayRestClient;

import org.junit.jupiter.api.Test;

class RefundEvidenceTest {
  @Test
  void requireExactProcessedCommand() throws Exception {
    var client = mock(RazorpayRestClient.class);
    var gateway = new RazorpayGateway(client, null, null, null);
    var mapper = new ObjectMapper();
    var data = mapper.createObjectNode();
    var refund =
        data.putArray("items")
            .addObject()
            .put("payment_id", "pay")
            .put("id", "r")
            .put("amount", 500)
            .put("currency", "INR")
            .put("status", "pending");
    refund.putObject("notes").put("obligation", "key");
    when(client.fetchPaymentRefunds("pay")).thenReturn(data);
    assertThat(gateway.findExistingRefundId("pay", 500, "other")).isNull();
    assertThatThrownBy(() -> gateway.findExistingRefundId("pay", 500, "key"))
        .isInstanceOf(IllegalStateException.class);
    refund.put("status", "processed");
    assertThatThrownBy(() -> gateway.findExistingRefundId("pay", 499, "key"))
        .isInstanceOf(IllegalStateException.class);
    assertThat(gateway.findExistingRefundId("pay", 500, "key")).isEqualTo("r");
  }
}
