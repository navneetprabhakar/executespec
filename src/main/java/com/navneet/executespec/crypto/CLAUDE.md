# Credential encryption

Required encryption is an invariant: `require-encryption=true` with `enabled=false` fails startup
before key lookup. Explicit optional local passthrough remains supported. Versioned envelope,
legacy read compatibility and primary/retired-key selection are unchanged. Never invoke Secret
Manager as an incidental test; use synthetic configuration and local key material.

## Rolling migration
Configure the same executespec.crypto.migration-writer-version on every replica during a
rotation, matching the chosen primary key version. Deploy readers for both versions before
changing the writer. Writes compare the stored value and reconcile zero or unknown row counts.
Keep prior decryption material until the final pass verifies all rows.
