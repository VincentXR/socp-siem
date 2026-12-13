# Capacity planning reference

The repository does not publish a universal EPS or tenant-capacity figure.
Capacity depends on the target cluster and workload. This reference defines the
bounded ceilings enforced by code and the metric queries used to derive a
deployment-specific capacity statement.

Two rules govern any number you publish from this table:

1. **Capacity is deployment-owned evidence.** Do not promote a figure here to an
   external claim without a measurement on the target cluster. Per
   [production-readiness.md](../production-readiness.md) and ADR 007, the
   repository does not certify EPS,
   HA, or RTO — this table tells you *what to measure and where the ceilings are*.
2. **Every ceiling below is a code/config constant, not an opinion.** The "governing
   signal" column names the metric or knob that binds it.

## Per-stage ceilings (read from configuration, not guessed)

| Stage | Bound | Where it is set | Governing signal to watch |
| --- | --- | --- | --- |
| Kafka ownership per topic/group | active consumers <= min(partitions, group members); default 6 partitions, with 3 workers in the multi-instance rehearsal | `infra/init-sql/kafka/create-topics.sh` (`PARTITIONS`, `DETECTION_PARTITIONS`) | topic/group lag and assigned partitions; adding consumers beyond the partition count does not add owners |
| Detection engine queue | 100,000 queued events per engine, weighted by event count for batches | `platform/socp-rule/src/main/java/com/socp/rule/engine/RuleEngine.java` | effective replicas <= partitions; queue saturation surfaces as lag, not a dropped event (bounded, fail-closed) |
| Search hot cache | estimated-byte budgets per tenant and process, plus tenant/event-count caps | `services/search-config/src/main/java/com/socp/search/config/persistence/store/SearchStore.java` | `SOCP_SEARCH_CACHE_MAX_BYTES_PER_TENANT`, `SOCP_SEARCH_CACHE_MAX_BYTES_TOTAL`, and warm-up bounds; estimates are admission weights, not exact retained heap |
| Search parse configuration | 512 effective rules/tenant, 32 global rules, 64 KiB serialized rule, 100 rule IDs/source; 2,048 compiled source/binding cache entries/process | `ParseRuleStore`, `LogSourceRequest`, `ParsePipelineResolver` | Measure rule-read/compile latency and heap on the actual rule mix. Cache count is bounded but compiled-rule byte weight and historical over-limit catalogues are not covered by these limits |
| Search output targets | 128 tenant-owned targets/tenant; request URI 2,048 characters and token 4,096 characters | `SinkTargetStore`, `SinkTargetRequest` | New writes are capped; historical over-limit catalogues can still make full-list reads expensive |
| Detection watchlists | 500 owned names per tenant; 10,000 members/list; 256 characters/member. Rule cache defaults to 10,000 entries and 64 MiB estimated weight, with 1s refresh; oversized entries bypass cache | `WatchlistLimits`; `socp.detect.watchlists.cache-max-entries`, `cache-max-weight`, `refresh-ms` | Measure cache churn and DB read latency with the target list distribution; limits do not establish a supported EPS. Mutation quotas use database namespace locks across replicas |
| Outbox drain batch | Ingestion admits 1–4 cohorts (default 4), 32 keys/200 rows per cohort and 16 rows/key, with configured producer submission concurrency (1–32); Alert event/delivery acquire capacity before claim (1–32), and ClickHouse alarm deliveries batch up to 32 rows per tenant into one HTTP/1.1 `JSONEachRow` insert. One local drain runs per publisher; rule-change delivery is sequential. These four contexts recover at most 100 stale rows per 30-second pass and exhaust at most 100 pending rows per 30-second pass; admitted I/O can outlast the admission deadline | [ADR 005](../adr/005-outbox-lifecycle.md); [ordered ingestion](../ingestion-parsing.md#ordered-outbox-batches) | `socp_*_outbox_oldest_pending_age_seconds` — pending age tracks whether drain rate keeps up with commits; a large stale backlog requires multiple recovery passes |
| OpenSearch indexing | daily template with deployment-owned shard/replica counts, concurrent per-partition bulk write (`SOCP_OS_INDEXER_CONCURRENCY`, 1–64, default 6; `SOCP_OS_INDEXER_MAX_POLL_RECORDS`, 1–10,000, default 1,000) | `socp.opensearch.index-shards` (1–1,024, default 1), `index-replicas` (0–32; development default 0, production default/minimum 1), `OpenSearchIndexerProperties` | Provision enough data nodes for every replica and verify actual allocation; configuration alone is not HA evidence. `socp_opensearch_indexer_records_total{stage=...}` counts attempts, so retries/tails prevent treating equality as a unique-event oracle |
| Ingest backpressure | bounded admission on sampled active PENDING outbox backlog (`SOCP_INGEST_BACKPRESSURE_PENDING_LIMIT`, default 100,000; `0` disables) sampled every `SOCP_INGEST_BACKPRESSURE_SAMPLE_MS` (default 5,000 ms) | `IngestionBackpressure`, `IngestRuntimeProperties.Backpressure` | `socp_ingest_backpressure_pending`, `socp_ingest_backpressure_rejected_total`; rejects new ingress with HTTP 503 while at/above the bound without dropping committed events (sample failures fail open) |
| Retention delete | bounded rounds, hourly | search retention worker | `socp_search_event_retention_lag_seconds`, `socp.search.event.retention.delete.rate.rows_per_second` |
| HIPS history retention | default 1,000 rows per transaction, at most 10 batches per pass; 10-second budget for starting batches | `socp.hips.history-retention.*`; [history retention](endpoint-forwarding.md#history-retention) | `socp.hips.history.retention.lag.seconds`, last-success time, duration and last-deleted gauges; every receipt reference protects history, and no fixed disk-size guarantee follows from the batch budget |

The partition count is the parallelism ceiling for its topic and **cannot be shrunk
later** (see [Kafka provisioning](kafka-topic-provisioning.md)); sizing detection
replicas is therefore a function of `DETECTION_PARTITIONS`, not an independent dial.

## Deriving observed capacity from live metrics

On a disposable loopback stack with the existing collector/metrics credentials,
the bounded short-run entry point is:

```bash
python3 build/verify-load-soak.py --allow-local-fixture \
  --mode capacity --seconds 120 --stages 250,500,1000,2000 \
  --warmup-eps 50 --warmup-seconds 120 \
  --require-state-snapshot --report-dir .cache/load-capacity
```

`capacity` is separate from the original 1–100 EPS pressure profile. It allows
1–5 increasing stages, 1–12,000 canonical EPS, 60–120 seconds per stage, and at
most 2,000,000 unique events including warmup, with benign hosts distributed across
`SOCP_LOAD_BENIGN_HOSTS` (default 4,096) routing keys. Requests carry at most 200 events,
with four sending workers, eight outstanding requests, and duplicate replay.
On macOS hosts without `/proc` or cgroups, resource monitoring falls back to
`vm_stat` and `ps` counters (`memorySource: darwin-vmstat`) for the host. The
Docker VM running the middleware is guarded separately at 87.5% of its own
memory cap (`dockerVm`), and its kernel OOM-kill counter feeds the OOM guard;
the run fails closed if no running container exposes the VM's `/proc`.
Threshold entities use reserved, non-overlapping blocks in 198.18.0.0/15, each
sized to the mode's full event budget plus batch-rounding headroom (20,480
addresses for capacity runs, so a report directory holds six capacity
reservations).
Keep the report directory across repeated runs to reserve earlier blocks.
The declared backlog guard is `max(1000, targetEPS * 5)` records; the end-of-stage
drain limit remains 15 seconds. A failed stage stops escalation. Exact identity
reconciliation, error/health/resource checks and fresh persisted checkpoints
remain required; queued ingestion alone does not establish detection capacity.

The Full Stack E2E manual input `run_load_capacity` runs the `canonical-capacity`
job after SQL integration, startup, API, browser and pipeline checks. It uses one
canonical Detection process with four state shards (`SOCP_DETECT_STATE_SHARDS=4`).
The regular full-stack job uses the same shard count for recovery regression.
Chaos/rebalance/migration checks remain in the separate
required PR-triggered Full Stack run on the same commit; the capacity dispatch
skips those scenarios and is not a substitute for that run. It gives Search a 512 MiB G1 heap and Detection a 768 MiB G1 heap, each with eight
database connections. The rest of the single-runner stack stays unchanged. Record
the actual machine/commit/profile from its artifacts. This run measures neither
routed multi-replica throughput nor long-duration stability or production capacity.

Built-in stateful rules use entity copy-on-write undo boundaries on the event
path. Full snapshots retain their serialized recovery format; parallel layouts
include the shard count in their compatibility version. Audit digests prefixed
`entity-delta-v1:sha256:` cover sorted touched-key
projections, including TTL/capacity removals; historical unprefixed digests cover
full snapshots. Compare only like schemes. Custom rules retain the full-snapshot
fallback until they implement `beginMutation()` with equivalent rollback semantics.

Detection splits at most 128 Kafka records from one partition into ordered
tenant/state-shard groups. Groups run on their independent engines concurrently;
events within one group remain sequential. Journal claims use one bounded lookup and
JDBC insert batch; rule results, risk changes, alert outbox entries and completion
receipts commit together. Each event keeps its trace context and audit envelope.
Built-in rules retain touched-key undo records; custom rules retain their
full-state fallback. Failed persistence restores the entire batch boundary
and discards staged suppression decisions. Checkpoints capture
the complete batch state and its final offset. Completion timestamps retain
evaluation order at PostgreSQL microsecond precision for journal replay.
Timeouts wait on the original completion future; ownership loss prevents offset
advancement. Every tenant's journal claim finishes before any group is submitted.
After dispatch, all submitted futures must settle before either acknowledging the
partition prefix or falling back to record retry. A failed group does not undo a
committed sibling; its terminal receipts make retry idempotent. Unsupported input
uses the existing record retry path.
Adjacent queued Kafka batches under the same partition assignment coalesce up
to the same 128-event limit, without adding a delay to quiet partitions or crossing
pending-journal replay tasks. Their byte reservations remain held until the
combined work completes. `socp_detection_batch_records_count` and `_sum` expose
the completed partition-batch count and total events. The
`socp_detection_batch_state_units_count`, `_sum` and `_max` series describe the
planned state-unit fan-out; they do not independently prove concurrent execution.
The engine can combine already admitted groups into one durable commit of at
most 256 events and 64 ownership guards. Caller admission remains 128 events,
SQL preclaims remain 64 rows, and the shared undo budget remains 4 MiB. This
coalescing adds no batching delay and does not increase the queue's event bound.

Deployments enable independent state engines with `SOCP_DETECT_STATE_SHARDS`
(1–256, compatibility default 1). Use the same count on all Detection replicas;
drain and restart the cluster when changing it. All layout checkpoints have
a bounded fingerprint containing the routing hash version, shard count and rule
semantics. A different layout triggers full retained-journal replay instead of
restoring incompatible state and skipping its history. Legacy checkpoints without
a layout fingerprint also rebuild from the journal, even with one shard, because
their original shard count is unknown. The retained window must
cover the rules being recovered. Sharding does not make canonical cross-dimension
rules complete: use the routed input contract for that guarantee. Do not infer a
capacity increase from the configured shard count; repeat the exact workload and
inspect durable completions, lag, fan-out and identity reconciliation.

The capacity workflow warms the same complete chain with 6,000 events at 50 EPS
for 120 seconds before the measured stages. Warmup must meet its declared rate,
finish draining and pass exact identity reconciliation; failures still stop the
run. The measured rate, lag and drain limits are unchanged. CLI defaults remain
10 EPS for 20 seconds for a cold-start comparison. Record the declared warmup
with every result: warmed steady-state capacity does not certify cold-start
capacity. Warmup counts towards the total event bound. `resources.jsonl` also
records bounded per-process CPU counters and start ticks, without command lines
or environments, to distinguish application CPU from middleware contention.
The load driver reuses HTTP handlers per thread and TLS trust mode so certificate
store initialization does not compete with the measured services on every request.
Loopback redirect restrictions and the separate verified TLS context remain active.

Manual capacity runs retain bounded JFR CPU, socket and lock-wait samples for
Search, Detection and Alert in `.cache/capacity-profile`. The recording starts
from an empty event set and excludes environment and system-property events.

Ingestion publication claims and settles bounded same-tenant routing-key
prefixes in two database transactions, with ordered acknowledged Kafka delivery
between them. A cohort contains at most 32 keys, 16 rows/key and 200 rows.
A processing or delayed head blocks competing publishers. Each reserved key
waits for its preceding broker receipt before sending the next event; claim
tokens fence late completion. Interrupted prefixes use stale-claim recovery. The default
submission concurrency is 8; independently, database cohort concurrency is 4
(`SOCP_INGEST_OUTBOX_COHORT_CONCURRENCY`, clamped to 1–4). Reduce it when database
connection contention rises. Each drain admits at most 256 rounds within a
2-second admission budget (`SOCP_INGEST_OUTBOX_CONCURRENCY`,
`SOCP_INGEST_OUTBOX_MAX_DRAIN_ROUNDS`,
`SOCP_INGEST_OUTBOX_MAX_DRAIN_DURATION_MS`). No transaction holds database
connections while waiting for the broker. Selection finds each earliest PENDING
key head from the covering index before checking due time and processing owners.
It prioritizes independent heads, prefetches at most 16 rows/key and 200 overall,
and fetches payloads last. Conditional claims acquire row and unique-key locks;
a delayed, exhausted or unclaimed predecessor fences its pending successors
even if selection prefetched their identities. Stale recovery and cleanup use
their separate bounded `FOR UPDATE SKIP LOCKED` operations.
Batch transactions preserve API and Kafka topic contracts. Queue access-path
upgrades require Search V21–V25 and Alert V27–V29. Search isolates active indexes
and decouples vacuum eligibility from retained history. Alert selects at most
100 due identities by `next_attempt_at, created_at, id` before loading payloads;
this prioritizes eligibility time rather than creation age among independent
deliveries. Exhaustion filters by attempt count before ordering and locking its
bounded candidates, preserving `updated_at, id` order and `SKIP LOCKED`. Status counts
use `count(*)` so non-null IDs do not force historical payload reads.
These migrations preserve receipts, per-key ingestion ordering, claim tokens and
retries. Ingestion, Detection alert/route, and Alert event/delivery publishers
throttle stale-claim recovery and attempt-exhaustion sweeps to at most once per
30 seconds per publisher (matching V21's active-index predicate on ingestion);
backlog gauge aggregation is throttled by `SOCP_INGEST_OUTBOX_BACKLOG_METRICS_MS`,
`SOCP_DETECT_ALERT_OUTBOX_BACKLOG_METRICS_MS`, and
`SOCP_ALERT_OUTBOX_BACKLOG_METRICS_MS` (each default 5,000 ms) so high-frequency
async triggers do not repeat aggregate scans. Alert V29 makes delivery-queue vacuum eligible after 10,000 dead versions,
with zero vacuum scale factor, table cost limit 1,000 and index cleanup enabled.
It preserves the instance analyze policy. Check worker scheduling and completed
vacuum times; eligibility does not guarantee immediate cleanup.
Schedule index creation in a maintenance window with temporary disk headroom.

When throughput falls as history grows, record query buffer reads and I/O time,
dead tuples, WAL bytes and checkpoint frequency alongside stage timers.
Frequent WAL-triggered checkpoints can amplify full-page writes; evaluate
`max_wal_size` and `wal_compression` for the deployment's disk/CPU budget.
Keep `fsync`, `full_page_writes` and synchronous commits enabled. A faster
isolated query or quieter checkpoint log does not establish pipeline capacity.

Table vacuum thresholds control eligibility, not when a worker runs. Compare
`last_autovacuum`, dead tuples and queue-selection latency against the
instance's `autovacuum_naptime`; a long scheduling interval can still leave a
rapidly changing active index full of dead versions. Shortening the interval
affects every database on that PostgreSQL instance, so measure maintenance I/O
and foreground commits together. A small threshold can make vacuum repeatedly
scan retained identity indexes; analyze should have its own modification budget.
Alarm-delivery backlog gauges use a separate
30-second schedule to keep retained-history aggregation off event triggers.

Repeated short diagnostics can interrupt an automatic vacuum before it finishes.
Record completed vacuum times and dead-tuple counts before comparing runs; an
eligible but repeatedly interrupted worker does not maintain the indexes. If
maintenance has fallen behind, use a separately measured ordinary
`VACUUM (ANALYZE, INDEX_CLEANUP ON) t_detection_event` on the intended database,
with a bounded statement timeout and sufficient I/O headroom. This reclaims dead
row versions without deleting live receipts. Record that maintenance in the next
run's baseline; do not attribute its benefit to an application-code change.

On Docker Desktop, record guest `MemAvailable`, `SwapFree` and paging activity
as well as host memory pressure and each container's `memory.events` and
`memory.swap.current`. Stable host Swap and zero application-container Swap
do not establish that middleware in the VM is free of paging. Adjust only the
budget implicated by the measurements and repeat the same workload; neither
heap limits nor configured container limits are resident-memory measurements.

Search ingestion batches JDBC inserts in groups of 32. The PostgreSQL profile
enables driver multi-row insert rewriting. New outbox entities use
`persist` despite their assigned UUIDs; loaded entities retain update semantics.
Insert reordering stays disabled because the database enqueue sequence orders
same-key publication. The enclosing transaction still covers canonical events
and publication intents, including the separate immutable payload table introduced
by Search V26. Only new intents use the narrow lease row; historical payloads stay
readable in place. Claim and acknowledgement updates no longer copy those new
payloads into each row version. Measure the additional insert against saved update
WAL and buffer traffic; this layout does not guarantee an EPS target. A failed JDBC batch rolls the whole transaction
back. Detection's repeated completion observation leaves an existing terminal
receipt and its completion timestamp unchanged; ownership fencing still runs.

Detection V38 adds an active tenant/topic index for exact `pendingEvents` counts.
The query predicate avoids stale zero-frequency status estimates choosing a
terminal-history index. It is neither an approximate counter nor the independent
durable-completion oracle used by capacity acceptance. MVCC dead versions still
require vacuum; record heap fetches and buffer reads when diagnosing slow counts.

Canonical-event publishes share one Kafka producer. `SOCP_KAFKA_LINGER_MS`
(0–5,000 ms, default 0) and `SOCP_KAFKA_BATCH_SIZE_BYTES` (default 65,536) are
deployment knobs for coalescing sends into fewer broker requests; each record
still waits for its own `acks=all` acknowledgement before its outbox row settles.
`delivery.timeout.ms` and the local receipt timeout are derived from 30 seconds
plus linger to satisfy Kafka's invariant when linger is non-zero. Independently,
`SOCP_INGEST_BACKPRESSURE_PENDING_LIMIT` (default 100,000; `0` disables) guards
API ingress against unbounded outbox growth by sampling the active PENDING count
every `SOCP_INGEST_BACKPRESSURE_SAMPLE_MS` (default 5,000 ms) under system RLS
scope; a failed sample fails open so metrics trouble does not cause an ingest
outage. These are tuning and protection knobs, not capacity evidence: measure any
change on the target cluster with the same workload before publishing a
throughput figure.

Run these against Prometheus during the load window you want to characterise; they
are the same series the [alert thresholds](../observability-stage-metrics.md) use, so
capacity headroom and paging share one source of truth.

```promql
# 1. Ingest throughput (events/s) per indexer stage
rate(socp_opensearch_indexer_records_total{stage="write"}[5m])

# 2. Detection completed throughput and its terminal split
sum by (outcome) (rate(socp_detection_event_completed_total[5m]))

# 3. End-to-end latency budget by stage (Timer -> seconds, p95)
histogram_quantile(0.95, sum by (le, stage) (
  rate(socp_detection_event_stage_seconds_bucket[5m])))

# 4. Headroom proxy: how far the lag is from its paging threshold
socp_kafka_consumer_lag / 10000

# 5. Steady-state error/poison rate that must stay flat for the window to be "capacity"
#    and not "incident":
increase(socp_detection_dlq_handoff_total{outcome="committed"}[15m])
delta(socp_ingestion_outbox_dead_count[15m])
```

A window is a valid capacity observation only when (5) is ~zero: throughput measured
while poison records are being shed or outbox rows are going DEAD is measuring a
degraded path, not capacity.

## Workload profile to record per measurement

A capacity statement is meaningless without the axes it was measured under. Record
alongside every number:

- **tenants** active, **rules** active, and **state cardinality** (distinct rule-state
  keys), because detection cost scales with rules x state keys x window events;
- **event rate** and **payload size distribution** (OpenSearch field-cardinality risk —
  see the mapping-guard item);
- **instances per stage** and the **partition count** they map onto;
- **PostgreSQL** connection-pool ceiling (`SPRING_DATASOURCE_HIKARI_CONNECTION_TIMEOUT`
  is pinned in the chart; the pool `maximum-pool-size` is the concurrency ceiling on the
  event path).

## Consolidation candidates

`build/runtime-topology.json` marks `alert-incident` and `soar-notify` as
`evaluate` consolidation candidates. ADR 007 requires `context`, `transaction`,
`failure`, **and** `capacity` evidence before any candidate is promoted. The `capacity`
check must cite a produced artifact (this table's derivation run) rather than a boolean;
until it does, the candidate stays `evaluate`. There is no repository-wide aggregate
capacity promotion — `verify-runtime-consolidation.py --candidate NAME --require-evidence`
is the gate, and it is the per-candidate path, not a global claim.

## What is intentionally absent

No EPS headline, no "supports N tenants", no RTO/RPO number. Those require a load
generator and a target cluster the repository does not own. If you need a figure for a
procurement or an SLO, execute the queries above on your cluster and record them as
deployment evidence; this page exists so that recording is possible and bounded, not to
pre-fill it.

For Detection regex-heavy workloads, `SafeRegex` can reject an ASCII input
when none of a pattern's conservatively identified necessary literals occurs.
Possible matches still execute RE2/J. Optional/unsupported syntax and Unicode
input retain the original matcher, including Unicode case folding. Pattern
length/program limits still apply at compilation; this optimization does not
replace rule evaluation or change rule content.

Alarm delivery batches database transactions separately from network concurrency.
At the default concurrency of 8, two 4-row cohorts can progress independently;
eight same-tenant deliveries in two full cohorts use four database transactions
instead of sixteen. Selection stays bounded at 100 due rows; mixed tenants form
separate cohorts. Claims, transport calls and
unacknowledged receipts together remain bounded by the configured 1–32 permits.
This reduces commit overhead during retry bursts without suppressing retries or
acknowledging a downstream effect before its durable response.
