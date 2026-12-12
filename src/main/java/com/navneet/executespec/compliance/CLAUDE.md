
## Recovery and ownership

[V414](../../../../../resources/db/migration/V414__fence_run_erasure.sql)
registers the erasure attempt before enumeration. A newer attempt supersedes earlier
settlement. The admission fence applies until the live run set is empty and terminal
runs are tombstoned. Track physical object deletion separately.
