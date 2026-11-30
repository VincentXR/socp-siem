# Detection State Semantics

This document is the implementation contract for canonical source routing,
routed worker state, and the Detection-to-Alert Web hand-off. It describes
at-least-once transport with logically idempotent business effects; it does
not claim distributed exactly-once processing.

New journal rows use UUIDv7 physical storage IDs to keep primary-key inserts
near each other. The existing unique `(tenant_id, delivery_id)` constraint
remains the durable replay/concurrency boundary. Reads, completion and replay
resolve that logical identity, including rows with older name-based IDs;
upgrades do not rewrite IDs or receipts. Mixed-version writers still arbitrate
through the same unique constraint. Storage timestamps do not replace Kafka
positions, state ownership epochs or contiguous offset commits.

## Runtime roles

`SOCP_DETECT_RUNTIME_ROLE` selects one of three roles from the same
`detect-web` artifact:

| Role | Default | Responsibility |
| --- | --- | --- |
| `all` | yes | Local compatibility mode with management API and worker loops |
| `api` | no | Rule management, validation, dry run, watchlists, operational queries, and Outbox writes |
| `worker` | no | Kafka consumption, rule-change handling, state recovery, alert delivery, and secondary analysis |

The API role does not own Detection Kafka consumers, rule-change consumers,
snapshot replay, live rule engines, or Alert Outbox delivery. Its stats report
`detectionWorkerEnabled=false`. Rule mutations commit
`t_rule_change_outbox`; workers drain that durable boundary and reload their
local engines. Worker instances do not register management controllers and
retain only health, runtime, and internal secondary-analysis endpoints.

Production starts `detect-web-api` and `detect-web-worker` from the same image.
Gateway and rule-management traffic reaches the API role; the compatibility
`/detect-model/**` route reaches the worker's internal model endpoint. Workers
share the Detection database, Kafka group, and owner fencing, so they can scale
without making API restarts part of partition ownership.

The former `detect-model` capability is embedded in the worker artifact but
keeps its `detect_model` database, Flyway history, transaction manager, and
`socp-detect-model` consumer group. The `all` role remains a development
convenience; it does not weaken the production ownership or recovery contract.

## Ownership and routing

Canonical ingestion remains on `socp-events`; it is not repartitioned in
place. Detection routing v2 adds a separate durable hand-off:

```text
socp-events
  -> canonical source receipt + routing outbox
  -> socp-detection-routed-v2
       key = tenant_id | grouping_dimension | grouping_value
```

A stateful rule must declare `groupBy`; `keyField` remains a compatibility
alias and `routingField`, when present, must name the same dimension. ACTIVE
rules are compiled into one executable routing plan per tenant. Events are
fanned out once per **unique required dimension**, not once per rule. Shipped
content requires `src_ip`, `host`, `dst_ip`, and `user`, so the
bounded maximum is five deliveries per source event: one singleton stateless
copy plus four stateful copies.

The routed Kafka key is stable across retries and includes the tenant,
dimension and value. `eventId` remains the source evidence identity and is
used by business alert identity; each routed copy has a separate deterministic
`deliveryId` used only for transport/journal idempotency. The journal therefore
uses `(tenant_id, delivery_id)` while preserving `source_event_id` for
Evidence/Alert/Case traceability.

The stateless tuple is `(tenant_id, _stateless, source_event_id)`: its routing
value is the source event ID, so independent events can use different Kafka
partitions while retries preserve delivery identity. Consumers validate this
exact contract against real router output; a fixed `_once` value is invalid. Cluster
verification reconciles every `(tenant_id, delivery_id)` in the routing outbox
with a COMPLETED journal row, including all stateless copies; distinct source
coverage alone cannot establish complete fan-out processing.

Retry pauses are scoped to a local partition assignment. Revocation retires
that assignment before interrupting its worker lane. Late success, dependency
failure, PENDING replay, and DLQ callbacks cannot clear or recreate pauses in
the next assignment. Offset acknowledgement remains separately epoch fenced.

Aliases such as `username -> user`, `host.name -> host`, and
`source.ip -> src_ip` are resolved centrally. Composite dimensions use
`component+component` with bounded, length-prefixed values. Unsupported
grouping expressions or a deployment whose required dimension count exceeds
the configured bound fail closed and are exposed by the routing-plan API and
health contributor.

If an event lacks a value required by one stateful dimension, that dimension
copy is not invented from another field. The durable source receipt and routed
payload record `missing_dimensions`; other valid dimensions and the singleton
stateless copy may still proceed. Thus routed-v2 cluster-wide correctness is
claimed only for supported ACTIVE rules on events that actually provide their
declared grouping value.

The legacy canonical key policy is retained only for migration/rollback:
endpoint/audit events prefer `host`; other events prefer `src_ip`, then
`user`, `host`, and `dst_ip`. A legacy deployment with cross-dimension
state reports `LEGACY_PARTIAL` rather than presenting partition-local history
as complete.

Every canonical Kafka position gets a durable `t_detection_route_source`
receipt. The first business event materializes its bounded routing outbox;
producer retries that place the same `source_event_id` at another source
offset create another source receipt but reuse the existing delivery identity.
The source consumer can persist up to 32 new records from one partition and
tenant in one transaction, in source order. It checks both receipt and
delivery history before doing so. Replays, mixed tenants, repeated business
IDs and malformed records use the existing per-record path. A conflicting
insert rolls back the batch. The consumer commits the poll's Kafka offsets
after every partition's database writes have committed.
Source receipts default to 30-day retention, published route outbox rows to
seven days, and failed routing evidence to 90 days. These are bounded
idempotency/evidence horizons rather than unbounded in-memory caches.

Route publication claims and final state updates compare the persisted attempt
number. A stale scan cannot claim an intervening retry, and a late producer
cannot overwrite a newer claim or acknowledgement. Attempt numbers remain
monotonic for each route delivery; resetting them in place would break this
fence. Publication remains at-least-once: a broker acknowledgement followed by
a failed database update can still cause the same `deliveryId` to be resent.
The fence requires all route publishers to run this implementation; an older
worker can still perform an unconditional entity save during a mixed-version
rollout. Drain or stop old publishers before relying on the new guarantee.

Each publisher scan recovers at most 100 expired two-minute claims using
row locks with `SKIP LOCKED`, and retires at most 100 already-exhausted pending
rows. With a positive `outbox-max-attempts`, a crashed final attempt becomes
`DEAD`; the default `0` keeps retrying. Each query reads at most 100 ordered
key heads; a drain queries the next heads after publication, up to 64 rounds,
and stops starting new sends after ten seconds. This also drains a backlog
with only one active key without waiting for the next scheduled poll. An
already attempted delivery is not retried again within that drain; predecessor
fencing still prevents overtaking a failed or claimed head. A send already in progress
can exceed that drain budget: metadata/buffer admission and acknowledgement
each wait at most ten seconds. Claims use the actual per-delivery start time.
The canonical source consumer resets its restart backoff only after a durable
route write and Kafka offset acknowledgement, so repeated storage or routing
plan failures back off across new Kafka sessions (250 ms up to 30 s).

The routing topology fingerprint covers dimensions, source coverage, aliases,
schema and routing version, but not ordinary matcher/threshold/message tuning.
It is pinned durably per `(tenant, routing_version)`. A topology change under
the same routing version fails closed. A new topology requires both a new
routing version **and a new routed delivery topic**, because journal replay and
snapshot generations are namespaced by input topic. The new generation must use
shadow/prewarm/cutover rather than mixing old and new state ownership on one
topic.

### Migration modes and cutover

The runtime exposes three explicit modes:

- `legacy`: Detection consumes `socp-events` and remains the formal output
  path; enabling the router in parallel is allowed, but cross-dimension status
  is `LEGACY_PARTIAL`.
- `shadow`: Detection consumes the routed topic and builds journal/state, but
  Alert/Case/SOAR/notification and alert-stream side effects are suppressed.
  Legacy remains the formal output path.
- `primary`: Detection consumes the routed topic and becomes the formal output
  path.

A safe v1 -> v2 cutover first enables canonical -> routed publication while
legacy output remains active, then runs routed Detection in shadow until source
and routed lag are zero and the independent oracle passes. Primary routed
output can then be enabled before or together with retiring legacy output;
business alert IDs still derive from source evidence, so a short overlap is
absorbed by downstream source-alert idempotency. Shadow-era deliveries are not
re-emitted by primary: they were intentionally covered by the still-formal
legacy path, while their state history prewarms post-cutover windows. Rollback
returns Detection to the legacy input topic; topic-namespaced snapshots prevent
the routed generation from being restored as legacy state.

Stateful rules also expose an event-time policy:

```json
{"lateEventPolicy":{"allowedLateness":"60s","handling":"DROP"}}
```

Each grouping key keeps a monotonic watermark. A record older than
`watermark - allowedLateness` is late; `DROP` leaves both state and watermark
unchanged, while `ACCEPT` processes it without moving the watermark backwards.
The threshold and correlation state snapshots persist this watermark. A
missing policy is normalized to one rule window plus `DROP`, so old content
does not silently reopen an expired window.

Source clock sanity is a separate [trusted-ingress check](ingestion-parsing.md#future-source-clock-skew):
new HTTP events more than 30 seconds ahead of server receipt are rejected or
durably quarantined by default, before they can advance a rule watermark.
This rejects the two-minute-ahead timestamp that suppresses the shipped
one-minute `AUTH-BRUTE` rule; an explicit `5m` allowance reintroduces that risk.
The default does not exceed the shortest shipped stateful window or `DROP`
allowed-lateness budget (both 30 seconds). Tune source skew **plus** normal
delivery delay against both budgets: the shortest shipped window has no
delay margin at the default, and custom shorter/delayed-source rules may need
a tighter allowance. This is not a universal watermark guarantee. Direct
Kafka producers bypass the HTTP check and require their own trusted validation.
`SOCP_INGEST_MAX_FUTURE_SKEW` overrides the allowance and
`SOCP_INGEST_EVENT_TIME_ENABLED=false` explicitly disables it. Historical
events and accepted source timestamps are not clipped. Kafka/routed delivery,
journal replay, snapshot restore, and isolated rule dry runs do not revalidate
against the current wall clock. The ingress guard does not repair previously
poisoned state or supersede per-rule late-event handling.

Each Kafka `(topic, partition, state shard)` is also a durable state unit. The
Detection runtime claims `t_detection_state_owner` with a lease and monotonic
`fencing_epoch`. A revoke invalidates the old token immediately; the next
owner can take over only through the database compare-and-set path. The
`SOCP_DETECT_STATE_OWNER_LEASE` setting controls the lease duration and
defaults to 30 seconds. `SOCP_DETECT_INSTANCE_ID` is an optional operator
label; a JVM-unique suffix is appended so two processes do not share an owner
identity.

Every new state snapshot records the input topic as well as its partition and
owner-epoch vector. A checkpoint from another configured topic is rejected;
legacy snapshots without a topic are read through the compatibility path and
gain the current topic on their next successful save.

## Processing invariant

The central invariant is:

> A Kafka partition's committed offset may advance only to the highest
> contiguous offset whose durable Detection result (or durable DLQ hand-off)
> has completed.

For example:

```text
offset 100  COMPLETED
offset 101  PENDING
offset 102  COMPLETED
offset 103  COMPLETED

committable offset = 101
```

The consumer does not commit 104 until offset 101 also completes. A
`PartitionCompletionTracker` keeps this per-partition high-water mark. Kafka
polling remains non-blocking; each assigned partition has a serial processing
lane, while different partitions may be processed independently.

## Entity-risk read semantics

UEBA ranking and summary read the durable tenant-owned alert projection. The
stored score decays with a six-hour half-life; this projection is a weighted
alert accumulator, not a separately trained behavioral baseline. Rule-engine
baseline detection is a separate capability.

Ranking computes the displayed one-decimal decayed score across the tenant
before applying the requested limit (1-500). Ties use entity key order. Taking
an initial prefix by stored score is incorrect: an older high score can decay
below a newer profile that would otherwise be excluded. A future score
instant has zero elapsed decay. Valid stored scores are 0-100; values after
16 half-lives round to zero, so the SQL handles them without floating underflow.

Summary returns one aggregate row and does not hydrate profile JSON into the
application. Its level counts use the same displayed risk and integer-level
rounding as entity detail. This aligns near-threshold counts with visible
profiles; earlier summary code classified unrounded risk instead. Counts use
64-bit values without changing the JSON number envelope. Empty tenants return
zero counts and maximum risk. Each query uses one server epoch; separate
requests are not a common transactional snapshot.

Ranking, detail and summary request a five-second transaction timeout. Database work
still grows with tenant population; bounded response/hydration is not a fixed
query-cost, latency or deployment-capacity guarantee. The endpoint shape is
unchanged; counter storage uses V31 as described below.

## Backpressure

The consumer reserves estimated UTF-8 payload/header bytes and record counts
across in-flight, lane-queued, and deferred work. Process-wide defaults are
8 MiB (`SOCP_DETECT_MAX_PENDING_BYTES`) and 4,096 records
(`SOCP_DETECT_MAX_PENDING_RECORDS`), independent of partition and batch count.
Reaching either bound pauses all assigned partitions; heartbeat polls continue.
The one poll already returned by Kafka (at most 200 records) is retained and
drained without dropping records or advancing incomplete offsets. Consumption
resumes only after both totals fall to half their limits. Reservations survive
rebalance until each running or discarded task releases them exactly once.

Each partition also has `SOCP_DETECT_PARTITION_MAX_PENDING_BYTES` (16 MiB by
default) and a 1,000-task lane bound. Its pause clears only when deferred work
is empty, retained bytes fall to half the partition limit, and queued tasks
fall to 500 or fewer. Moving a deferred batch into a lane does not return its
reservation. Retry pauses remain independent of these limits. Already-fetched
oversized records can drain while consumption is paused. These are admission
estimates, not measured heap usage or a throughput guarantee: rule state,
Kafka fetch buffers and object overhead need separate headroom. Aggregate
`socp.detection.consumer.pending.bytes` and `.records` gauges expose retained
reservations without tenant or partition labels. Detection additionally applies
independent per-tenant event-rate, pending-byte, and active-routing-entity
budgets. A rejected HTTP admission returns 503; a rejected Kafka admission
remains retryable and leaves the partition offset pending. A tenant's budget is
never charged to another tenant.
If batch admission rejects a suffix before any event reaches the engine, the
admitted prefix returns its rate tokens and pending bytes; entity reservations
unwind in reverse order. Each permit settles once, so completion never refunds
an already processed event and repeated rollback cannot create extra tokens.

Rule evaluation has a per-rule circuit breaker. A malformed rule failure
(`IllegalArgumentException`) is isolated immediately; repeated
other runtime failures open the rule after three attempts. The rule's mutable
state is restored to its pre-event snapshot before isolation, while healthy
rules on the same event continue. The circuit is cleared by rule reload or
after its cooldown probe. Assembly is defensive in the same direction: rule
documents are filtered on their lifecycle status before anything is parsed, and
each remaining document is compiled inside its own guard, so a rule that cannot
be constructed at all is skipped and counted in `stats().isolatedRules` instead
of failing the whole tenant engine.

## Event lifecycle

The journal uses three durable states:

```text
PENDING       claimed, but durable Detection effects are not complete
COMPLETED     Outbox/state effects committed; safe to skip on replay
DEAD_LETTERED terminal input whose DLQ hand-off was durably acknowledged
```

The claim API additionally returns `NEW` when it inserts a fresh `PENDING`
row. A duplicate claim sees the existing state:

- `PENDING`: replay the event;
- `COMPLETED`: skip the event;
- `DEAD_LETTERED`: skip the event.

### Failure classification and same-session recovery

A successfully parsed canonical event is **not** a poison record merely because
execution failed. The Kafka boundary classifies failures by explicit cause type
and stage:

- dependency/transaction/persistence/connectivity failures, runtime recovery,
  timeouts, backpressure, and unknown execution exceptions remain retryable;
- stale ownership is retryable but fences the old epoch immediately and forces
  a consumer-session rejoin so only the current owner can continue;
- only deterministic input-shape/record parsing failures are eligible for DLQ.

`processing-max-attempts` is a per-round pressure budget, not a terminal retry
count. Spending a round keeps the partition blocked and the serial lane retains
responsibility with exponential backoff plus jitter. The consumer thread keeps
polling, and it alone applies Kafka `pause`/`resume`; backpressure and failure
retry are independent pause reasons, so clearing one cannot prematurely resume
the other. Dependency recovery therefore does not require a process restart or
rebalance.

An evaluation timeout also does not start a second evaluation while the first
future may still be running. The retry token retains the original completion
future and waits on it. If durable evaluation already completed but the final
journal `markCompleted` failed, recovery retries only that finalization step,
not the rules or durable sinks.

DLQ hand-off has the same scheduling responsibility: a true poison record may
advance its offset only after the DLQ publish is acknowledged and any applicable
terminal journal row is durable. A DLQ outage keeps the partition blocked and is
retried in the same consumer session. Later completed offsets remain pinned
behind the earliest unfinished offset.

The normal Kafka path is:

```text
claim event as PENDING
    ↓
partition-local RuleEngine completion Future
    ↓
EventAlertSink transaction
    ├── insert 0..N Detection Alert Outbox rows
    └── mark journal COMPLETED
    ↓
completion tracker
    ↓
commit only the contiguous partition offset
```

The primary Detection sink commits the Outbox and journal completion in one
transaction, including zero-alert events. After its completion future and
ownership callback succeed, the consumer does not repeat the journal write.
Shadow and source-compatible sinks retain explicit consumer finalization.
Repeated compatibility finalization preserves the original completion timestamp.

The rule worker creates one immutable `DetectionResult` before entering the
sink. It contains the canonical input event and Kafka position, the executable
rule-version map, digest-only before/after state changes, candidate and emitted
alert lists, suppression decision, and `tenant|eventId` idempotency key. The
Alert Outbox stores this metadata beside each emitted alert; state bytes remain
in the versioned snapshot store. A failed durable commit therefore never
publishes a result whose in-memory state is treated as successful. That
rollback restores changed state **and** discards the candidate alerts each
rule had accumulated for the failed event, because pending alerts are not part
of the serialized snapshot; without it a rolled back event would deliver its
alerts against the next event's result.

Built-in stateful rules use an event-local undo log for affected keys, including
new keys and keys removed by idle/capacity eviction. Evaluation cost therefore
does not include copying every unrelated entity window. Full checkpoints retain
the existing versioned JSON representation. Third-party `StatefulRule`
implementations default to full-state rollback until they implement the mutation
contract.

Custom Java rules overriding the mutation SPI must be rebuilt for this
`1.0.0-SNAPSHOT` change: `StatefulRule.beginMutation()` returns `StateMutation`
in place of `RuleStateMutation`. Mutations use explicit `rollback()`; `close()`
releases undo data rather than implicitly rolling back unless committed. The
`RuleStateMap` mutation functions now encode and decode undo state, replacing
the previous copy/encode pair. Rules that use the default full-snapshot fallback
do not need their own mutation implementation. Existing overrides must adapt
and verify successful commit, rollback, TTL and capacity eviction before upgrade;
an old type alias cannot preserve these lifecycle semantics. This is a Java
extension SPI change, not a checkpoint JSON or HTTP/event schema migration.

New built-in audit entries include `digestScope: affected-keys-merkle-v1`.
Their SHA-256 digests cover sorted affected keys and length-framed before/after
Merkle fingerprints, with a distinct marker for an absent key. Tree fingerprints
separate maps, ordered lists and scalar values; map keys are sorted and immutable
evidence fingerprints are reused. Undo trees copy mutable containers while sharing
immutable evidence, avoiding full evidence JSON serialization per event. These
are not full-checkpoint checksums. An absent `digestScope` retains the historical
`full-state-v1` interpretation; the older `affected-keys-v1` scope remains readable.
Old journal rows and checkpoints require no migration. Consumers comparing digests
must compare like scopes. Undo records remain private and are discarded after
processing; raw state is not added to audit records. Immutable evidence JSON is
reused across windows under a process-wide 4,096-entry / 8 MiB weight limit;
this is a cache budget, not a measurement of live heap. Eviction affects only
encoding work and preserves the existing checkpoint bytes. Cache lookup uses
immutable event instance identity, avoiding repeated field-map hashing. Equal
events reconstructed during replay may occupy separate entries within the same
bound; durable delivery identities and checkpoint content are unchanged.
Checkpoint assembly retains immutable member references until it can allocate
one exact-size output buffer. Transfers between the rule and checkpoint
envelopes, and base64 encoding for persistence, avoid intermediate public-array
copies while public byte accessors remain defensive. PostgreSQL V37 selects LZ4
for new snapshot values; existing PGLZ values remain readable without a rewrite.
The JSON/base64 format, checkpoint cadence, position vectors, ownership fences
and optimistic generation checks are unchanged. Faster compression can require
more stored bytes and WAL, so measure both CPU and write volume.
Map-key scalar fingerprints reuse a separate process-wide cache capped at 256
field names and 64 KiB estimated retained weight. Keys longer than 128 characters
are not cached; event values are never stored there. Eviction changes only
encoding cost, preserving the same Merkle bytes and audit scope.
Untouched mutations reuse the same immutable empty digest. Batched journal
completion writes the existing audit JSON fields directly without constructing
intermediate map trees; escaping, nullable positions, digest scopes and alert
identities retain the same contract. A commit can reuse internally encoded
rule-version and unchanged-state fragments. The cache ends with that commit,
holds at most one version map and 64 unchanged fragments, and limits each
encoded cache to 64 Ki characters. Larger fragments and changed state retain
normal encoding; every journal row still contains its complete audit JSON.

The ordered worker path commits queued results in event order, in adaptive
batches of up to 32 events (`-Dsocp.rule.commit-batch-size`, hard maximum 64). Collection waits at
most 1 ms for the next queued event and stops after the first alert candidate
or a 4 MiB estimated undo budget (one event may exceed that threshold). This
preserves suppression ordering. Journal completions and alert outbox writes
share one transaction; failure rolls back every prepared event in reverse
order. Every committed position is recorded before any completion future can
trigger a checkpoint. A failed post-commit position callback blocks checkpoints
until state recovery. Owner rows are locked once per transaction, in sorted
order shared with checkpoint writes; this cache never survives transaction
completion or suspension into a nested transaction.

Three or more uncached ownership checks can share a fresh scalar row-lock
query and a bulk lease renewal in the same transaction. Every owner/epoch is
validated before renewal. Parameterized ordinal ordering matches the single
guard/checkpoint lock order independently of database collation. Smaller sets
retain point updates; failed or rolled-back checks do not populate the cache.

Kafka polls reserve bounded partition work without waiting for database I/O.
Each serial lane pre-admits its group using bounded JDBC insert batches (maximum
64 records per transaction). The PostgreSQL profile enables
`reWriteBatchedInserts` so these inserts execute as multi-row server statements;
receipt uniqueness and whole-transaction rollback still apply. The existing-delivery
lookup keeps its tenant
parameter in a scalar subquery, preserving tenant/delivery index bounds when
PostgreSQL statistics do not yet include a new tenant. It returns only that
tenant's receipts. This does not acknowledge an offset. A lane admits
up to 128 events (`socp.kafka.processing-batch-size`, maximum 128), also bounded
by 1 MiB and the partition byte budget; one oversized event may proceed alone.
Before admission, the lane can combine adjacent work already queued by earlier
polls under the same assignment, within those limits. It adds no collection
delay, stops at replay/task barriers, and retains every combined task's byte
reservation until processing finishes or the assignment is revoked.
Mixed state-unit batches use the existing 128-event atomic API. Single-unit
admission also preserves that 128-event prefix across separately bounded
64-event journal transactions. Generation-pinned submission does not wait
for one half to commit before admitting the other. Global queue/byte bounds
and the 64-row SQL preclaim limit remain unchanged.
Only consecutive NEW receipts with one tenant, engine shard and partition,
and distinct delivery IDs, share an ordered submission group. When the sink
supports atomic completion, the entire preclaimed group enters the engine as
one queue item and shares one durable future. This prevents a partially queued
prefix from becoming many small transactions. Already queued groups can merge
within 256-event/64-guard commit bounds; each original group remains atomic.
The service pins one engine generation and preserves each event's tenant and
Kafka trace. After acquiring the generation lock and before submission, admission
rechecks the caller's exact assignment and interruption status. A revoked lane
waiting for replacement cannot enter the replacement engine with old receipts.

The worker still evaluates state in order. An atomic group failure rolls back
the whole group before record-level retry. The compatibility path retains
per-event submission and adaptive commits: a failed sub-batch cancels
unevaluated successors in its submission group before completing futures;
an already committed prefix remains durable. The lane waits for every original
future to settle before retrying failed entries through fresh journal checks.
Malformed records, existing receipts and duplicate IDs remain serial barriers.
Ownership loss retires the assignment immediately until revoke/reassignment;
late work cannot acknowledge it. Contiguous offset tracking remains authoritative.
The legacy `socp.detection.db.transactions`
event counters count logical durable boundaries, not physical SQL transactions.

Watchlist cache hits do not open database transactions. Cache misses retain the
existing tenant-scoped SELECT, refresh interval, weight bound, and cross-instance
visibility policy; writes still use explicit durable transactions. Checkpoint
callbacks install the source event's tenant explicitly before accessing the
snapshot store, including callbacks running after the worker scope has closed.

State and ownership locks that span database I/O use `ReentrantLock`, allowing
Java 21 virtual threads to release their carrier while waiting. Using a JVM
monitor around those waits can starve all carriers during a checkpoint even
when the database and heap have spare capacity.

The explicit atomic-batch API accepts at most 128 events and commits them in
one sink transaction. Its per-event undo records are retained until that commit;
exceeding the 4 MiB estimated undo budget rejects and rolls back the whole batch
before the sink is called. Unlike adaptive batches, it does not commit a prefix.
Immutable evidence shared by multiple undo records is charged once by object
identity within that transaction. Evidence already charged to the bounded 8 MiB /
4,096-entry process cache is pinned there until all undo owners release it;
each separate undo container, reference and accounting entry still consumes
the 4 MiB transaction budget. Cache pressure evicts only unpinned entries and
uses uncached encodings when pinned entries leave insufficient room. Uncached
payloads are charged in full to undo, so neither budget expands or depends on
the same object being counted twice. Success, failure and rollback release pins.
Atomic batches evaluate their events in order and capture each event's audit
diff before evaluating the next. Once all candidates are known, suppression
reserves only their affected lock stripes in a fixed order. The reservation
lasts through the result transaction and is committed only after its durable
acknowledgement. A failed transaction discards staged suppression decisions;
an alert-free batch takes no suppression locks. Unrelated tenants or shards
therefore do not wait behind a process-wide suppression lock during database I/O.

Detection V34 selects LZ4 compression only for PostgreSQL `result_json` writes.
It changes storage metadata without rewriting existing receipts; old PGLZ and
new LZ4 values remain readable together. PostgreSQL builds must include LZ4
support; H2 skips this physical storage policy. Budget the brief table lock
for migration and measure CPU, WAL and storage with the deployed payload mix.

Journal completion uses one bounded SQL `MERGE` over the batch's delivery IDs,
timestamps and result summaries on both PostgreSQL and H2. The tenant/delivery
unique identity selects each row; its existing status decides whether to write
the result. Terminal receipts remain unchanged, missing receipts fail the whole
transaction, and per-event microsecond timestamps preserve evaluation order
during replay. This avoids executing a separate server UPDATE for every event
inside a JDBC batch; the transaction still includes alert outbox writes and all
ownership fences.

Already queued atomic batches for the same tenant and engine can share one
transaction, with at most 256 events and 64 original ownership guards. Caller
admission remains capped at 128 events; the 4 MiB undo budget and queue limits
remain unchanged. The worker checks for compatible arrivals between preparation
groups, before committing. It does not wait for new input. Undo-budget fallback
retries original groups separately without collecting more work. The
worker preserves queue order and every original atomic boundary; different
tenants, repeated delivery identities, non-ordered guards and queue barriers
stop collection. Every original guard remains attached to its batch's first
result. All durable position callbacks finish before any caller's future can
trigger a checkpoint. Combined failures roll back all prepared state and
suppression. If combining otherwise valid batches exceeds the 4 MiB undo
budget, the worker first restores all state, then processes the original
batches separately. No extra batching delay is introduced for a quiet queue.

A bounded Kafka partition prefix may contain several tenants or state shards.
Such mixed-state prefixes use the explicit atomic path per state unit; a
single-state prefix retains ordered adaptive batching. The consumer claims the journal rows per tenant, then submits one ordered atomic
batch per state unit to its own engine without awaiting the preceding unit.
The partition prefix remains unacknowledged until every submitted future has
settled successfully and every unit's ownership fence is current. A synchronous
post-commit observation groups at most 64 same-tenant units in one ownership
transaction with the existing global lock order; it still checks assignment
and every persisted epoch, including already-terminal deliveries. Transient
observation failures retry only these checks, without evaluating or completing
the journal again. A synchronous
admission error also waits for already submitted units before record-level retry;
timeouts retain the original futures. Completed sibling receipts survive another
unit's rollback and are skipped on replay. Each engine records only its own
partition-offset vector, so a faster shard cannot checkpoint a slower shard's state.

`socp.detect.state.shards` controls the independent engine count per tenant.
Checkpoint compatibility fingerprints include the shard count, routing
hash version and rule semantics. Changing the layout invalidates those snapshots
and rebuilds from the retained journal. Legacy checkpoints with no layout
fingerprint also require full retained-journal replay, including on a single-shard
deployment; their original shard count cannot be inferred. Apply one shard count
consistently to the cluster and drain/restart it when changing the layout; canonical cross-field
limitations still require the routed delivery contract.

For Kafka records, the durable sink evaluates the current state-unit fence
inside that transaction before the Outbox/journal commit. Checkpoint rows also
store a partition-to-owner-epoch vector; `JpaDetectionStateSnapshotStore`
locks and compares those owner rows before writing a generation. This closes
the race where an old worker finishes after a rebalance. Direct HTTP/unit
ingestion keeps the source-compatible no-owner path.

## Error classes

Terminal input errors produce one dead-letter decision that covers two durable
writes: the record on the configured Kafka DLQ and the journal's
`DEAD_LETTERED` row for the normalized `eventId` under the event's own tenant.
Both share a single bounded retry (`socp.kafka.dlq-handoff-max-attempts`,
default 5, first wait `socp.kafka.dlq-handoff-retry-delay-ms`), and the
partition offset advances only after both succeeded. Temporary infrastructure
failures remain `PENDING`, stay on the partition lane, and are retried with
backoff. A worker-wide outage - recovery not ready, ownership lost, or a
non-serving runtime role - is classified apart from a per-record failure and is
withheld instead of terminalised: no DLQ write and no offset commit, so the
record is redelivered once the worker serves again.

When the hand-off itself exhausts its attempts it is abandoned rather than
retried forever: the completion is withheld, the offset stays pinned at that
gap, the record is redelivered on the next poll, rebalance or consumer-session
restart, and `socp.detection.dlq.handoff{outcome="abandoned"}` plus an ERROR log
report it. A permanent wait would block every later record on the partition, and
silently skipping would turn a broker outage into lost stream position. The
Kafka routing key is never used as the dead-letter identity; it travels as the
`detection-routing-key` header for entity-level correlation.

This distinction prevents a PostgreSQL timeout or broker outage from being
silently converted into a committed offset.

## Recovery and rebalance

Kafka event, route-source, rule-change and secondary-alarm consumers start on
`ApplicationReadyEvent`, after Spring singleton initialization and application
runners finish. Starting replay from a bean initialization callback can publish
transaction events that resolve another bean while the main thread holds the
singleton lock. Repeated ready notifications must not create a second poller.

At startup and `onPartitionsAssigned`, Detection rebuilds rule windows only
from `COMPLETED` journal rows belonging to the current assignment. Replayed
`PENDING` rows are then submitted as live work on their owning partition lane.
COMPLETED rows used to rebuild rule state are read in bounded pages across the
configured retention window. The checkpoint-vector replay keeps Kafka offsets as
its correctness boundary (never completion timestamps, which producer/database
clock skew can reorder); the `(tenant_id, status, kafka_partition, kafka_offset)`
composite index added in Flyway V23 lets that partition/offset-ordered scan be
served in index order instead of fetch-then-sort. PENDING rows are different:
startup/rebalance prefetch is capped by `SOCP_DETECT_STATE_REPLAY_PENDING_MAX`
(default 100) and streamed page by page, so a backlog is never materialized into
one heap-resident list. This cap is not a recovery truncation: rows beyond the
prefetched prefix still sit behind uncommitted Kafka offsets and are redelivered
through the normal consumer path, where an existing PENDING claim is processed
and then marked COMPLETED.

The time window remains an explicit recovery boundary and should be chosen as:

```text
longest enabled rule window + allowed lateness + safety margin
```

The replay boundary is `SOCP_DETECT_STATE_RETENTION` and defaults to `24h`;
it is independent from terminal-row cleanup. Cleanup uses separate clocks rather than treating every terminal row as
interchangeable. `COMPLETED` rows default to seven days and are eligible for
state-replay retention cleanup; `DEAD_LETTERED` rows default to 90 days so the
durable failure evidence outlives the normal replay window. Both are
configurable with `SOCP_DETECT_STATE_COMPLETED_RETENTION` and
`SOCP_DETECT_STATE_DEAD_LETTER_RETENTION`. The effective completed retention
is never shorter than `SOCP_DETECT_STATE_RETENTION`, because those rows are
the source of truth for replay. `PENDING` rows are never removed by retention
maintenance.

On a transient sink/database failure, the assigned partition's in-memory rule
engine is rebuilt from completed journal rows before retrying the pending
event. This prevents a failed attempt from leaving threshold/correlation state
incremented twice. The rebuild replaces every owned engine, so it runs once per
failed record and never for a worker-wide outage: rebuilding behind every
withheld record would turn one outage into a full rebuild per record per lane.

A rule hot reload is narrower than a rebuild and is scoped to the tenant that
edited content. Only that tenant's engine keys enter `RECOVERING`, their live
engines are drained without being closed, and installation happens under the
lifecycle write lock. When every surviving stateful rule has an identical full
definition and state compatibility version, the live engine retains those rule
instances and their checkpoint boundary. Stateless edits and rule removals then
require neither serialized copies nor journal replay. All shards are checked
before installation; alert output metadata is part of the definition fingerprint.
New or changed stateful definitions still restore replacement engines from
durable state before swapping. A reload that fails at
any of those steps keeps the previous engines serving and leaves the affected
keys for the recovery schedule to retry, so one tenant's rule edit neither stops
the tenant's detection nor opens a rejection window for the other tenants in the
process. On a worker that accepts a rule write, the post-commit reload opens a
fresh database transaction before taking the catalogue lock and is attempted
before the local write response. A failed rebuild still follows the recovery
path; other workers reload asynchronously from the durable rule-change outbox.
Process-wide recovery remains reserved for startup and a full Kafka assignment
rebuild.

HTTP and Kafka completion callbacks checkpoint the exact engine instance that
processed their events. They do not reacquire the lifecycle read lock to look it
up while hot reload holds the write lock and waits for those callbacks to drain.

On owner loss, the old worker fails the fence before the durable sink or
transactional checkpoint. Any result that completed before the takeover is
still safe to replay because alert identity and journal completion are
idempotent; the replacement owner rebuilds from the durable journal and its
checkpoint vector.

## Alert delivery stages

The Detection alert outbox publisher has two logical delivery stages:

```text
PENDING
  -- Alert Web 2xx --> DELIVERED
  -- original alarm Kafka acknowledgement --> PUBLISHED
```

On the normal path, `DELIVERED` is an in-memory transition: the publisher goes
from its optimistic `PROCESSING` claim directly to durable `PUBLISHED`. This
removes an intermediate database transaction from every alert. If the second
stage fails, `DELIVERED` is persisted as the recovery point, so retrying it does
not recreate the HTTP alert. Failed Alert Web calls return to `PENDING` with
exponential backoff.

A crash after Alert Web acknowledges but before `PUBLISHED` is saved leaves a
stale `PROCESSING` row without a durable delivery timestamp. It is therefore
returned to `PENDING` while attempts remain and may repeat the HTTP request; Alert Web enforces
`(tenant_id, source_alert_id)` idempotency and absorbs that replay. This is the
intentional at-least-once trade-off that permits the shorter happy path.

Each claim receives a fresh UUID in `claim_token`. Successful publication and
failure updates require both `PROCESSING` and that token; an expired worker
cannot complete or reset a newer worker's row. Attempts alone are insufficient
here because operator requeue resets the counter. Expiry, completion, retry,
discard, and requeue clear the token. The claim also compares the scanned attempt
count so its retry decision uses the actual persisted count.

Each scan recovers at most 100 expired two-minute claims and retires at most
100 exhausted `PENDING`/`DELIVERED` rows. Both updates lock a fixed candidate
batch with `FOR UPDATE SKIP LOCKED`. Expiry at the last attempt becomes `DEAD`;
other expiry resumes the persisted HTTP delivery stage. Delivery capacity is
acquired before the database claim, and a local drain admits no further sends
after its stage deadline. The current external calls may finish after the drain
budget; the budget is an admission bound, not an end-to-end request timeout.
No other drain starts locally while those calls finish.

Flyway V24 adds the nullable claim token without rewriting existing rows.
Apply the migration before running the new publisher. Existing `PROCESSING`
rows without tokens recover through lease expiry. Drain or stop all old
publisher binaries before relying on ownership fencing: they still save
detached entities without comparing a token. This database fence cannot cancel
an already-sent HTTP/Kafka request; downstream idempotency remains necessary.

## Crash matrix

| Crash point | Recovery result |
|---|---|
| Before canonical route transaction | Canonical Kafka offset remains uncommitted; source record is retried |
| After route outbox/source receipt commit, before canonical Kafka commit | Redelivery reads the frozen source receipt and does not recompute the plan |
| Same source event is produced at another Kafka offset | A new source receipt is written; existing deterministic deliveries are reused |
| Route outbox publish acknowledged, before `PUBLISHED` update | Publisher may resend; downstream `deliveryId` journal identity absorbs the duplicate |
| Before routed journal claim | Routed Kafka redelivery claims the delivery |
| After `PENDING` commit, before rule evaluation | Kafka redelivery or pending replay evaluates it |
| During RuleEngine processing | The event remains pending; its partition cannot advance |
| Old worker after partition revoke | Owner fence fails; no new Outbox/checkpoint generation is committed |
| Before Outbox + `COMPLETED` transaction | Transaction rolls back; state is rebuilt and event is retried |
| After Outbox + `COMPLETED`, before Kafka commit | Kafka redelivery sees `COMPLETED` and skips it |
| After Alert Web publish, before stage update | HTTP replay is idempotent by `sourceAlertId` |
| After original alarm publish, before stage update | At-least-once duplicate is absorbed by alert identity |
| Terminal input, DLQ publish not yet acknowledged | No journal terminal row and no commit; the hand-off is retried within its bound |
| Terminal input, hand-off bound exhausted | Hand-off abandoned with `outcome="abandoned"` and an ERROR log; the offset stays pinned at that gap and the record is redelivered on the next poll, rebalance or session restart |
| Journal `DEAD_LETTERED` row written, DLQ publish retried afterwards | Redelivery skips the event on the `DEAD_LETTERED` row; the DLQ entry is the payload evidence, and `COMPLETED` never overwrites a terminal row and vice versa |
| Worker-wide / global unavailability (`DetectionUnavailableException`: store down, recovery not ready, ownership lost, or a non-serving role) | Withheld, not terminalised: reported by `socp.detection.processing.withheld{outcome="globally_unavailable"}`; no DLQ write, no offset commit, and the bounded DLQ hand-off budget is **not** consumed (the outage is not this record's fault). The `PENDING` row is redelivered once the worker serves again. |

## Rule version boundary

Pending events are evaluated by the currently active ruleset after restart.
Rule reloads drain affected in-flight work before replacing the active
ruleset. The journal is not a historical rule-runtime store.

Stateful snapshots use a composite compatibility version in the form
`<state-format>:<state-semantics-fingerprint>`. The fingerprint covers the
business/content version, executable rule configuration, and the detection and
state routing plan versions. A mismatch invalidates the snapshot and forces
journal replay instead of applying old state under new semantics.

## Shared entity-risk projection

Rule windows remain partition-owned hot state, but entity risk is a shared
PostgreSQL/H2 projection. `t_entity_risk_alert` uses the deterministic alert ID
as its idempotency boundary; `t_entity_risk_profile` is updated under a row
lock. Consequently, any Detection instance can serve the same accumulated
risk after rebalance without relying on instance-local memory.

V31 introduces `t_entity_risk_counter` with exact nonnegative `BIGINT` counts
per tenant, profile and rule/MITRE key. This removes the historical 8,192-character JSON
capacity limit that could roll back alert projection as distinct rules grew.
New and legacy profiles convert on their first write: seed counters, clear
legacy JSON, advance the profile and insert the alert receipt in one transaction.
A failure rolls everything back, leaving the same alert retryable. After acquiring
the profile lock, the writer checks the receipt again, because another instance
may have applied the alert while this writer waited.

Unconverted profiles remain readable from their original JSON. Invalid,
negative or out-of-range legacy counts fail closed and need operator repair
from authoritative history. Counter keys retain the previous JSON field's
8,192-character ceiling and are stored as ASCII JSON strings to preserve
controls and Unicode on PostgreSQL. Hashes index exact encoded keys; updates
also compare the encoded value so a collision cannot silently combine keys.

Ranking/detail read profiles and counters in one repeatable-read transaction.
A single bulk counter query returns at most eight techniques and five rules
per selected profile (at most 500 profiles). Counter ties use the database's
ordering of encoded keys. Legacy ties use Java key ordering; a tied subset can
therefore change on conversion. Returned rows and key lengths are bounded;
database ranking work and persistent cardinality still grow with history.
There is no automatic counter or idempotency-receipt retention policy.

For an existing deployment, stop old Detection writers, apply V31, reapply
`infra/postgres/tenant-rls.sql` for the new tenant-owned table, and upgrade all
Detection API/worker instances before resuming writes. Mixed old/new writers
are unsupported. A format constraint rejects old JSON writes to converted
profiles; old readers cannot interpret converted counters. V31 leaves existing
JSON and row versions untouched until conversion. Rollback to pre-V31 binaries
requires an explicit data conversion plan, not just switching images.

## Secondary analysis scope

`AlertForwarder` includes `occurredAt`, trigger source/host and a `triggerEvent`
envelope containing the trigger's original message and typed fields in the
durable alert payload. The secondary consumer analyzes that trigger using
the primary alarm's event time. Previously queued payloads remain readable
through their matching `triggerEventId`/`evidence` entry; legacy direct inputs
without evidence use their explicit `source`, `host`, `message` and optional
`timestamp`. The primary `entity` is never assumed to be a source IP. IP and
action conditions depend on actual trigger fields.

The five built-in secondary rules run on primary-alert trigger samples, not
on every original log or on all evidence rows. Thresholds and sequences thus
count those samples only; this optional path does not replace the main
Detection rule stream. Rule working state is replica-local, while the
source-alarm receipt still deduplicates processing and durable result rows.

The alarm follow-up (`AnalyzeService`, `socp-alarm-original`) splits durable and
replica-local state. `t_analyzed`, its source-alarm receipt and the entity-risk
projection are durable and shared, so any replica answers the same rows. Storm
collapsing and the five-minute window are this process's own counters: the
alarm key is the alert identity, so one `(tenant, rule, entity)` storm is spread
over every partition and over the worker replicas, and a replica therefore judges
the threshold on roughly its own share of the stream. The threshold is
configurable (`socp.detect.model.storm-suppression-threshold`), the collapse is
counted (`socp.detect.storm.suppressed`), and it is no longer invisible on the
durable receipt: a collapsed analysis records `SUPPRESSED` with
`result_count` equal to the rows actually persisted, and `/stats`, `/window` and
`/analyze` carry the deciding `instance` with `scope=replica-local`.

## Explicit non-guarantees

The current design does not claim:

- exactly-once delivery across Kafka, PostgreSQL, and downstream services;
- strict ordering across different Kafka partitions;
- cluster-wide state contribution from an event that does not contain the
  grouping value required by that rule; the missing dimension is recorded
  instead of guessed;
- cross-dimension correctness while intentionally running the legacy canonical
  Detection mode; that mode is migration/rollback only and reports
  `LEGACY_PARTIAL`;
- recovery beyond the configured retention/lateness window;
- cluster-wide storm collapsing or cluster-wide five-minute window aggregation
  in the secondary-analysis path; both are per-replica counters;
- loss-free recovery if the Detection database remains permanently unavailable
  and no external durable Kafka/DLQ capacity remains.

These boundaries keep the contract testable without presenting a local
consumer-group implementation as a general-purpose stream processor.

### Checkpoint scheduling and startup recovery

Checkpoints require both `socp.detect.state.snapshot-every-events` (default 500)
and `socp.detect.state.snapshot-min-interval-ms` (default 5000). The first eligible
checkpoint can run immediately; subsequent attempts, including failed writes,
are coalesced within the interval. `SOCP_DETECT_STATE_SNAPSHOT_MIN_INTERVAL_MS`
overrides the interval; zero retains event-count-only scheduling. This bounds
checkpoint work during bursts without delaying journal completion or acknowledging
uncommitted work. A longer interval increases the journal tail replayed on restart.

Kafka assignment recovery first acquires the partition leases and enumerates
journal tenant IDs in bounded pages without decoding their payloads. Historical
tenant/shard engines stay absent until their first event or bounded pending-row
replay needs them. Cold restoration is serialized and uses the coherent
snapshot-plus-tail path before evaluation; publication rechecks the exact
assignment, so a revoked restore cannot become a replacement engine. No rule
watermarks, journal rows, or active engine state are discarded to reduce memory.

Stats never materialize cold engines, including before the first Kafka assignment
and on compatibility paths. Configured rule counts still come from the rule
store. `stateRecovery.restorationMode` is `on-first-event` after lazy assignment,
`materializedShards` counts this tenant's live engines, and `deferredUntilEvent`
identifies an absent worker engine whose admission is ready. READY means admission
can perform this restoration, not that every historical tenant is resident. A
history-free default warmup first checks the normal checkpoint/replay path; a
restored checkpoint is not counted as `warmedWithoutHistory`. Explicit
`restoreAll` and stores without tenant discovery keep the eager compatibility
path. Existing process startup readiness before the first Kafka assignment does
not establish partition ownership; assignment must be observed separately.

Missing,
corrupt, incompatible or mixed-partition snapshots fall back to a tenant-scoped
journal replay. An assignment cannot restore a snapshot containing a revoked
partition. Checkpoint tails filter tenant, topic, status, partition and offset in
SQL, so already checkpointed payloads are not decoded again. Checkpoint JSON
versions and durable event identities remain unchanged.

Checkpoint replacement reads only the previous row ID, timestamp, partition
vector and optimistic version. It does not load the previous serialized state.
After validating every rule's progress and owner fence, the store compares each
row version while replacing the payload. A lost version race aborts the entire
generation, including earlier sibling updates; new-row uniqueness conflicts
also roll back the generation. Recovery still reads the unchanged base64 state
format, and existing PGLZ/LZ4 rows remain compatible. This bounds transient
checkpoint allocation without changing checkpoint frequency or replay coverage.

Audit serialization reuses a scratch text buffer within one bounded commit,
retaining at most 64 Ki characters of capacity. Larger results discard that
buffer before the next event. Returned audit Strings remain independent and
preserve the existing JSON fields and escaping; no result evidence is omitted.
