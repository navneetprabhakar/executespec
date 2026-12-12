# Billing delivery and top-up settlement

Signed deliveries enter BillingWebhookEventRecorder before business effects. Admission commits
independently. The outer transaction locks the matching gateway, ID, type and JSON body. A
committed success suppresses redelivery. Failed work keeps its original receipt. Historical unresolved
dependencies require signed redelivery. The Stripe dashboard log is a projection.

[V411](../../../../../resources/db/migration/V411__bind_topup_invoice_work.sql) adds the Stripe
quote and AI top-up invoice queue. Drain old writers and reconcile historical pending quotes.
A winning credit writes an obligation in the same transaction. TopupInvoiceQueue polls every
30 seconds by default (billing.invoice.poll-ms). Each attempt owns a row lock and transaction.
Five failures move work to REVIEW. USD goes directly to REVIEW to avoid incorrect INR entries.
Confirm payment, currency and tax breakdown before resolving a review item. Legacy run packages
retain the previous path. This change does not qualify subscription journals or refunds.

## Recovery and ownership

[V416](../../../../../resources/db/migration/V416__refund_ownership.sql)
holds unresolved legacy refunds for manual reconciliation. Stop all previous refund writers
before upgrade. Retry the stored command using the obligation UUID for both provider notes
and the [refund idempotency header](https://hdfcbank-collectnow-docs.razorpay.com/api/refunds/normal-refunds-idempotent/).
Only an exact processed response can settle an automated refund. Reconcile missing credit
notes and notices manually for older commands without invoice evidence. Voiding a journal does not reverse a
gateway transaction. Revenue and GST summaries now subtract credits.
Managed credit arithmetic rejects nonfinite amounts. The run reservation still needs an
explicit no-spend release mechanism.

[V419](../../../../../resources/db/migration/V419__billing_delivery_recovery.sql)
schedules recovery for newly admitted receipts after two minutes. The worker uses row locks,
skips disabled gateways and backs off on rollback. Monitor unprocessed rows with eight attempts
or a null retry date and check admission errors against provider records. Processing errors
retain the established HTTP 200 acknowledgement. Successful Stripe audit rows are monotone.

[V420](../../../../../resources/db/migration/V420__subscription_write_version.sql)
adds optimistic subscription versions. Webhook processing takes user and organization
transaction locks before entitlement changes. Conflicting equal-time or undated updates
after an established high-water mark remain pending for reconciliation.

EntitlementTransitionPolicy sets the user then organization lock order and the remaining
paid-source rule. The period-end sweep reacquires current subscription state in its own
transaction after obtaining both locks. Busy entities defer to the next sweep. Stripe checkout
requires matching entity, plan and customer evidence before projection.

### Refund document recovery

[V421](../../../../../resources/db/migration/V421__refund_document_recovery.sql)
adds private refund invoice and usage fields on billing_gateway_obligation. Stop prior
writers and drain or individually reconcile pre-upgrade settlements before cutover.
For new commands, both the immediate gateway call and the drainer leave confirmed
refunds for RefundDocumentRecovery. The one-minute sweep locks due rows and checks
the original payment, invoice, currency and owner. The credit note, journal, payment
audit and transition to NOTICE_PENDING commit together. CreditAllocation distributes
rounding units across the remaining components using largest remainders. Each credit
retains original buyer and seller snapshots.

- REVIEW requires payment and invoice reconciliation after five failed document attempts.
- NOTICE_PENDING means the document committed. NOTICE_REVIEW reserves an uncertain
  handoff. Check delivery records before any manual resend.
- NOTICE_REQUESTED records requests to both asynchronous mail paths. It cannot prove
  delivery. Monitor provider outcomes separately. Never replay the gateway to recover mail.
- Null document state on a historical refund means the original context is unavailable.
  Check prior credit notes and notices individually. This migration does not backfill them.

### Paid-source projection after V420

Subscription creation, cancellation, provider transitions and period-end processing share
user then organization transaction locks. Recompute each scope separately. Include unexpired
cancelled periods. Use the auth tier ranking and preserve organization mode if no mode is known.
Unresolved plans or conflicting top-ranked sources require reconciliation. Do not retry a
provider charge to recover a local projection. Historical conflicts require independent review.

[V422](../../../../../resources/db/migration/V422__subscription_activation_binding.sql)
records the subscription on a new gateway activation claim. Only the same subscription can
replay that claim as a duplicate. Missing payment IDs, conflicting owners and unbound historical
claims require reconciliation. Drain old writers before migration. Never backfill from current
tier, retry a charge, or discard historical claims to make replay succeed.
