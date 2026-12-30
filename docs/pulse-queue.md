# Pulse queue operations

## Event acknowledgement

For policy-accepted batches both transports commit event rows in PostgreSQL before enqueueing Redis work. Only then may the client discard the batch. A failed enqueue can leave committed events behind. Keep the original event IDs on retry. The unique index absorbs repeated inserts. PostgreSQL must be available during upload and its own durability settings govern event survival.

## Durable audit and crash work

Apply V003 before deploying the new producers. Drain previous producers and their Redis processing lists first. Previously committed rows have no reliable processing marker and are deliberately not backfilled. The envelope flag `eventsCommitted` skips a second event insert. Legacy envelopes and policy dead letters default to false.

The event insert creates one PostgreSQL work row for each newly accepted Runtime, Crash or Error event. Duplicate IDs create no work. Audit rules and crash aggregation run in a separate coroutine even during Redis outages. Updating aggregates and deleting the work row share a transaction. A killed process releases its locks and leaves the task available. A failed transaction schedules another attempt with a delay from one second up to five minutes. Retries have no fixed limit. This covers database projections only. External notification delivery needs its own delivery guarantees.

Two consumers can poll the same database. A transaction-scoped advisory lock serializes read-modify-write operations on shared aggregates. Monitor the backlog before increasing input rates. The foreign key keeps unprocessed source events from being removed. Investigate repeatedly failing tasks before retention or deletion, and do not drop pending rows to clear an alarm.

```sql
SELECT count(*) AS pending, count(*) FILTER (WHERE attempts > 0) AS retried,
       max(attempts) AS max_attempts, min(e.created_at) AS oldest_input_ms
FROM pulse_event_work w JOIN pulse_events e ON e.id = w.event_row_id;
```

## Deploying replicas

Use one shared standalone Redis database with persistence enabled and one shared PostgreSQL database. Keep the same Redis key prefix on all replicas. Multi-key operations require a single Redis key space. Redis Cluster with keys in different slots is unverified.

Set `PULSE_CONSUMER_ID` to an exclusive, stable slot per replica, for example `worker-0` and `worker-1`. Use 1–64 ASCII letters, digits, underscores or hyphens. Reuse the slot when replacing a stopped worker. Never run two processes with the same slot. There is no lease or automatic takeover. Before scaling down, drain that slot or restart it with the same ID to recover its receipts.

A singleton without the variable uses the original processing key. Drain that singleton and check its processing depth before switching to named slots. Each admin status reports **local** processing depth and **shared** work, retry, dead letters and counters. Sum only the local processing depths across replicas.

## Redis access and recovery

Allow EVAL plus the underlying Redis commands on the queue keys. In particular enqueue uses RPUSH and INCR, acknowledgement uses LREM and INCR, and replay uses LINDEX, RPUSH and LPOP. Test these with the service ACL in staging before rollout. Keep counter keys numeric. Lua isolates operations from other clients but cannot undo earlier writes if a command errors. Preserve the existing LMOVE, list and counter permissions.

1. Restore storage and check both API availability and progress on the oldest queued events.
2. Inspect dead letters and correct the persistence error or package policy. Replay does not bypass validation.
3. With pipeline operation permission, POST to `/admin/pulse/pipeline/replay?limit=1000`. Recheck depth after each call. Concurrent operators may move fewer records than requested. An ambiguous network result requires a fresh inspection.
4. Verify event IDs, project and package in PostgreSQL. Delivery is at least once. Unacknowledged writes may be resent. Counter totals alone cannot establish completeness, especially after rejected batches or replays.

## Recovery throughput

`PULSE_CONSUMER_GROUP_SIZE` defaults to 32 and accepts 1–32. Set 1 for the previous single-batch path. The grouped path requires LLEN, LINDEX, LMOVE, LRANGE, LREM and INCRBY in addition to the existing commands. Verify script permissions before rollout. Do not share one processing slot across live processes.

One worker claims retry entries first. A group is limited to 512 KiB of encoded receipts, with one oversized head admitted for forward progress. More than 512 events or a decode/insert failure falls back to individual processing and retry budgets. The worker compares all ordered receipts before acknowledging the group. After an ambiguous acknowledgement, normal recovery and PostgreSQL event ID deduplication apply.

Set `PULSE_DRAIN_TRACE=1` only during diagnostics. Successful groups emit batch and row counts, Redis claim and receipt-read time (claimUs), consumer-side persistence time for outstanding rows (persistUs), and Redis acknowledgement time (ackUs). These include scheduling and transport. They exclude the initial event commit, idle polling, time queued before claim, decoding, audit and crash aggregation.

## Replica presence

The registration worker rejects entries queued for ten seconds or more with 503. Each database lock acquisition has a one-second transaction-local timeout. Excess admissions receive 429. These limits do not bound unrelated queries or transport time.

Registration uses a PostgreSQL transaction-scoped advisory lock keyed by project and device. Keep READ COMMITTED isolation so that the statement after lock acquisition sees the previous commit. A hash collision can serialize unrelated registrations. Use the same primary for registration and the immediate post-publication read.

Online publication needs Redis EVAL, SET with expiry, EXISTS and DEL on both `pulse:online:*` and `pulse:replaced:*` under the configured prefix. Replacement markers expire after 150 seconds and are excluded from the online scan. Check permissions before rollout. A heartbeat finding a closed registration cannot refresh its key. The database commit and cache update are separate operations. If an instance exits between them, cache visibility may lag until a heartbeat, reconnect or expiry. Do not treat online status as an authorization decision.

### Local regression

Start two test replicas on a disposable loopback database, seed the three apps from PulseKit tools/ingest/seed.sql and create an enabled global rule matching ProbeModule. With no other event producers, set PGHOST=127.0.0.1 and PGDATABASE to the test database. Run `python3 tools/check-event-work.py 39320 39327` with the two HTTP ports. The probe leaves synthetic rows in that database. It sends Runtime, Crash, Error and Analytics events, waits for the task table to drain, then resubmits the same IDs and checks both event and aggregate counts. Keep the total number of HTTP requests below the configured rate limit.
