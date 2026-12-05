# Ingestion parsing

`Vector` is the collector and transport. `search-config` owns the
source-specific parser pipeline and produces the canonical event consumed by
Detection and OpenSearch.

## Source bootstrap

The API service seeds example file and syslog sources for the `default` tenant
only outside the `prod` profile. Production startup performs no source-catalogue
read or write for examples; operators create and enable their own sources.
Upgrading to this behavior does not remove previously persisted example sources.
Review any existing `demo-auth-log`, `real-file`, or `real-syslog` entries and
disable or delete them explicitly if they are not intended production inputs.

## Raw HTTP admission

Authenticated collector/service ingress bounds the raw request before the
String/JSON message converter reads it. Search uses
`socp.ingest.limits.max-body-bytes` (default 16,777,216 bytes); HIPS uses
`socp.hips.ingest.max-body-bytes` (default 262,144 bytes). Supported raw limits
are 1–67,108,864 bytes. Oversized bodies return 413 before controller execution
or durable writes, including malformed JSON and unknown-length/chunked bodies.
The reader consumes at most the limit plus one byte to detect overflow; a
declared oversized Content-Length is rejected without buffering the body.
These are per-request bounds, not a concurrent-ingestion capacity guarantee.
Ordinary CRUD endpoints retain their existing admission behavior.

Detection's manual worker routes `/detect-web/api/v1/ingest` and
`/detect-web/api/v1/ingest/bulk` use the same pre-conversion byte reader, with
fixed bounds of 262,144 and 16,777,216 bytes respectively. Their existing
admin/analyst role checks run first; a size annotation grants no ingest
identity or permission. Oversized requests return 413 without admitting any
events, even when the JSON is malformed or UTF-8 uses multiple bytes per
character. Bulk's existing 1,000-line and per-line checks still apply after
admission, as do its accepted/rejected counts and queue backpressure behavior.

Search's decoded UTF-8 body, event count and per-event checks still apply.
HIPS's final forwarding-envelope limit also still applies because server
metadata and reserialization can increase size after raw admission. Configure
proxy limits and client batch sizes consistently with the owning service.

## Falco and endpoint envelopes

HIPS accepts Falco's native `time`, `source`, `tags` and `output_fields` in
addition to the existing endpoint fields. These correspond to the
[Falco JSON output contract](https://falco.org/docs/concepts/outputs/channels/).
The legacy `fields` object remains supported. The two maps together permit
at most 128 scalar entries, keys of 1–128 characters, values of at most 4,096
characters, and at most 65,536 characters of combined keys/values. Values may
be strings, finite numbers, booleans or null; nested maps and arrays are
rejected. Tags allow at most 64 nonblank strings of at most 128 characters.
Malformed/over-limit envelopes and blank-only events return 400 before durable
admission. These are character limits, not a byte-size claim.
The final HIPS forwarding envelope also has a UTF-8 byte limit (default
262,144 bytes); oversized serialized events return 413 and roll back history,
heartbeat and forwarding intent together. This catches JSON escaping expansion
that character limits alone cannot bound to Search's default event budget.

HIPS preserves the native envelope in history and forwarding payloads. It also
adds `timestamp` from `time` (preferred) or legacy `ts`, and `process` from
legacy `proc`, so generic JSON parsing can recognize those agent aliases.

The AUTO/Falco parser combines legacy `fields` with native `output_fields`;
native entries win on duplicate keys. It maps known process, host, file,
network and user fields, keeping `user.uid` as `user.id` rather than replacing
`user.name`. Canonical event source remains `falco` for the existing detection
routing policy; the producer's source such as `syscall` is `ecs.falco.source`.
The original merged fields and tags are retained as JSON strings at
`ecs.falco.output_fields` and `ecs.falco.tags`. Arbitrary vendor field names do
not create separate OpenSearch fields or override tenant/routing metadata.
Unmapped context remains available in stored event details; individual keys
inside the JSON string do not gain an independent query contract, and values
beyond the existing keyword indexing limit are retained but not indexed.

AUTO vendor extraction (Falco, Sysmon, auditd) retains explicit producer event
IDs and collector position fields before normalization. The extracted vendor
source still wins over a vendor-native `source` label. Retrying the same vendor
event therefore reaches the same event/outbox identity even without an HTTP
`Idempotency-Key`.

For Vector AUTO envelopes, a JSON object in `message` is parsed through the
same vendor/AUTO chain as a directly submitted line. Inner canonical fields
override envelope fields, and unrelated collector metadata is retained. JSON
envelope expansion is limited to four nested messages; deeper envelopes and
malformed inner JSON enter parse-failure quarantine. Ordinary unstructured
text remains a valid AUTO fallback. Explicit source JSON format continues to
use JSON parsing rather than silently selecting a vendor parser.

Explicit JSON source formats continue to follow the configured JSON parser;
this does not silently change a source's selected parser. Parser changes apply
to new ingestion, not to already persisted canonical events. Drain existing
HIPS forwarding work with compatible Search parser versions before rollout:
the additional canonical evidence changes the content fingerprint, so a retry
of a previously accepted event across parser versions can correctly return
409. Do not bypass that conflict or overwrite the existing canonical record;
verify its receipt before any operator replay. No schema migration is required.

## Canonical event contract

OpenSearch search pages reconstruct the stable `tenant|eventId` tie-breaker
from keyword doc values (`eventId`, or `eventId.keyword` in legacy text
mappings). They do not sort on `_id`, whose heap fielddata grows with the
entire shard even for a small tenant query. Existing physical and logical
cursors retain their ordering and compatibility. No reindex is required for
these supported mappings. Legacy documents missing a single keyword value
fail the query explicitly; repair their mapping/data before paging rather
than enabling `_id` fielddata or accepting incomplete results.

Kafka events use the versioned envelope in `schemas/canonical-event-1.0.json`.
`schemaVersion` and `tenantId` are explicit envelope fields;
`fields.tenant_id` remains only as a compatibility bridge for existing
Detection rules. During a rolling upgrade, consumers accept envelopes without
`schemaVersion` as legacy 1.0, but reject explicitly unsupported versions to
the topic DLQ.

The field registry in `schemas/field-registry.json` is the contract between
normalization, OpenSearch mappings, aggregation, and Detection content.
Additive revisions add a schema file and pass `build/verify-event-schema.py`.
The checker compares adjacent checked-in versions in numeric order, including
nested types/required fields, enums, constants, object/array contents, and
length/range constraints. It conservatively rejects changed structures with
unsupported JSON Schema keywords; it is not a general implication solver or
a substitute for preserving published schema history in review. A new typed
optional property can narrow a previously open object's accepted values and
is not automatically additive. Breaking wire changes need an explicit
producer/consumer migration and checker-contract update; the current envelope
marker remains `1.0`. ECS-style canonical keys remain the internal source of
truth; OCSF mapping is an export concern, not a second internal event model.

```text
collector → authenticated ingest → canonical envelope 1.0
         → PostgreSQL + ingestion outbox → Kafka
         → Detection / OpenSearch indexer
         → schema failure → socp-events-dlq (reason + original payload)
```

```text
Vector transform
  -> source_id / collector_tag / parse_format / parse_rule_ids / message
  -> tenant-scoped source resolution
  -> fixed parser (AUTO, SYSLOG, JSON, KV, CEF, LEEF)
  -> ordered source-bound rules
  -> canonical ECS fields + compatibility fields
  -> ingestion outbox -> Detection / OpenSearch
```

Enabled FILE sources require a nonblank path, and SOCKET/SYSLOG require a
listen address. KAFKA requires a topic and explicit reachable bootstrap servers;
the renderer does not silently assume a deployment broker. Disabled configurations may remain drafts;
enabling and rendering validate them again. The workbench sample parse is a
non-ingesting preview: it does not prove the remote collector is running or
trigger detection. After saving, validate and manually apply the generated
configuration on the collector, then check recent reception and source-scoped
log search. Category severity and field capability flags are descriptive
catalogue metadata, not runtime severity defaults or index-mapping changes.

Guided setup's indexed-event check explicitly uses **event time**, not receipt
time. Its default last-24-hour window can exclude a newly imported historical
log; select **all retained history** to remove that time filter. Both modes
keep the exact source query, authenticated tenant scope and 20-event result
limit. Search links preserve that range, and a matched event opens by ID with
no recent-time filter. Only a non-degraded OpenSearch response confirms an
observed indexed event; an existing historical record does not prove the
collector is running, that current configuration was applied, or that
downstream actions completed. The current SPL field catalogue does not allow
range comparisons on `fields.ingested_at`, so this check must not silently
claim to query receipt time.

For native Vector sources (`FILE`, `SOCKET`, `SYSLOG`, and `KAFKA`), the
renderer emits a source, its transform, and a bound sink input. The other
catalogue types (`WINDOWS_EVENT`, `AGENT`, `HTTP_API`, `DATABASE`, and `CLOUD`)
describe externally managed collectors and therefore emit onboarding comments
only; they never create a transform that references a nonexistent Vector
source. Mixed catalogues remain valid Vector configurations.

For `FILE`, `frequency` controls `glob_minimum_cooldown_ms`, the file discovery
interval. It does not filter old files. `ignoreOlderSeconds` is the separate,
optional file-modification-age policy and is the only setting that emits
`ignore_older_secs`; leaving it empty allows `readFrom=beginning` to read an
older historical file.

When a persisted source configures `timeField`, normalization reads that field
from the parsed event. Absolute timestamps keep their own offset; local ISO or
`yyyy-MM-dd HH:mm:ss[.fraction]` values use the source `timezone`. The resolved
instant is written identically to the PostgreSQL event and canonical Kafka
payload. A present but invalid configured timestamp is a parse failure rather
than silently becoming the receipt time. Sources without a usable configured
event time retain the explicit generated-time fallback marker.
An unset timezone means UTC. Editing an existing source preserves that unset
value (shown as "Default (UTC)" in the workbench); the new-source form's
Asia/Shanghai default must not be reapplied to existing sources.

Both `POST /search-config/api/v1/render` and
`GET /search-config/api/v1/sources/{id}/vector-config` return `text/plain`
configuration, not a JSON `ApiResult`. Clients must negotiate and read text
while retaining normal JSON error handling, authentication and cancellation.
Rendering does not apply the configuration to a collector.

### Future source clock skew

**The default 30-second allowance rejects the two-minute clock error that
would suppress the shipped one-minute `AUTH-BRUTE` rule.** It does not exceed
the shortest shipped stateful window or `DROP` lateness budget (both 30
seconds). This is bounded source-skew protection, not a universal guarantee
for custom shorter windows or delayed sources. An explicitly widened `5m`
allowance admits that two-minute error and can reintroduce the missed alert.
**Direct Kafka producers bypass this
HTTP ingress check** and must enforce equivalent trusted validation themselves.

New Search ingress checks the resolved source timestamp against one server
receipt instant, also persisted as `ingested_at`. The default maximum future
skew is **30 seconds**, inclusive. An event beyond that allowance becomes a
durable parse-failure quarantine entry with its original raw line and reason;
it is not published to Detection and cannot advance a grouping-key watermark.
The batch response counts it in `parseFailed` and `quarantined`, not `accepted`.
It counts as `acknowledged` only after quarantine persistence succeeds;
quarantine storage failure remains a retryable 503.

Configure `SOCP_INGEST_MAX_FUTURE_SKEW` (for example `30s`, `5m`, or `PT10M`)
to tighten or expand the allowance. Zero permits no future skew; a negative or
invalid duration fails startup. `SOCP_INGEST_EVENT_TIME_ENABLED=false`
explicitly disables the check for a controlled synthetic/future-dated import.
These map to `socp.ingest.event-time.max-future-skew` and
`socp.ingest.event-time.enabled`. They are deployment-owned settings, never
collector-controlled fields. Set them consistently across Search API replicas
and Detection workers when using the optional local HTTP ingress.

The same default applies to Detection's local `/api/v1/ingest` endpoint (400
on a rejected timestamp) and `/api/v1/ingest/bulk` (`rejected` count per line).
Rule dry runs deliberately permit future-dated simulation. Neither ingress
path clips accepted timestamps, limits historical age, or changes event IDs.
Configured source time fields and timezones are resolved before validation;
collector-supplied `ingested_at` remains quarantined user evidence.

This guard bounds tolerated clock error, not event-time lateness. Review the
shortest active rule window **and** the smallest `DROP` allowed-lateness
budget; keep the ingress allowance within both budgets, leaving room for
expected ingestion delay and out-of-order delivery, and synchronize source
clocks. Source clock skew **plus** normal delivery delay consumes these
budgets: the 30-second default leaves no delay margin at the shortest shipped
30-second window, so delayed sources may need a tighter allowance or an
explicitly reviewed rule-time policy. This is configurable risk reduction,
not a general guarantee: an accepted future timestamp can
still make sufficiently delayed records late or expire window evidence.
Existing Kafka deliveries,
durable journal replay and snapshots keep their original event-time semantics
and do not consult a new wall clock or the current ingress setting. Already
poisoned snapshots are not repaired by this change. Historical imports into an
existing live key still obey its monotonic watermark and late-event policy;
use isolated detection state/dry runs when independent historical evaluation
is required. Direct broker producers must enforce equivalent trusted ingress
validation; the HTTP guard is not a broker admission or ACL boundary.

## Identity and retry contract

The ingest endpoint accepts `Idempotency-Key` for clients that cannot attach an
event ID. The server first trusts a producer `eventId`/`event.id`, then a stable
collector position such as Kafka topic/partition/offset, file path/offset, or
batch/line. The request key is the next fallback and is scoped by tenant,
collector, line number, and payload fingerprint. A plain body hash is never used
as the event identity, so two genuine identical log lines remain distinct.

Events and their Kafka publication intents are committed in one database
transaction. The tenant-local `(tenant_id, event_id)` constraints make a retry
an idempotent acknowledgement. The response reports `created`, `duplicates`,
and `acknowledged`; reusing an identity with different canonical content is a
HTTP 409 conflict. A persistence error is HTTP 503 and means only the current
uncommitted HTTP request should be retried. Internal groups of 200 are flush
batches inside that request's transaction, not separate acknowledged commits.

Rendered and reference Vector HTTP sinks use the pinned Vector version's
effectively unlimited retry-attempt default, with exponential backoff starting
at two seconds and capped at 30 seconds. No finite attempt limit discards an
event during retryable 429/5xx responses or connection failures. Events keep
their identity in the disk buffer; when its 256 MiB capacity fills, the sink
applies backpressure. This does not make non-retryable HTTP responses or
non-durable upstream sources lossless. Re-render/redeploy existing collector
configurations to remove the old five-attempt limit; changing Search alone
does not change deployed Vector configuration.

The generated-config runtime regression can use the pinned container image
(`SOCP_TESTCONTAINERS=true`) or an explicit native binary of the same version
(`SOCP_VECTOR_BIN=/path/to/vector`). Run
`bash build/mvnw.sh -pl services/search-config -am -Dtest=VectorConfigRendererContainerTest -Dsurefire.failIfNoSpecifiedTests=false test`.
It validates the generated configuration, returns eight HTTP 503 responses
before a 200, checks unchanged replay bodies, and parses the received AUTO
envelope with the production registry. The separate historical-file container
case still requires Docker.

The ingestion publisher queries the next ordered head after acknowledgements,
including when only one routing key is active. Each head-discovery SQL statement
has a five-second database timeout; a nonempty selection starts the configured delivery
admission budget (two seconds by default). Subsequent queries share that same
admission deadline and the round limit. This is not a two-second wall-clock
limit for the whole invocation: database selection and in-flight acknowledged
delivery can take longer. A failed/contended head is not repeatedly attempted
within the same drain. Durable predecessor fencing, claim tokens and retry
backoff remain in force across worker replicas.

Selection first finds up to 200 eligible tenant/routing-key heads in due-time
and sequence order, then expands each selected key's first 16 pending sequence
positions. A delayed successor still occupies a position; due-time filtering
runs after the per-key rank limit. The final result contains at most 200 rows,
ordered first by position within each key, then by head due time, head sequence,
and member sequence. This admits independent heads before hot-key successors
consume the global limit. Identity breaks
otherwise equal sequence ties, including legacy duplicate sequences. A key
whose oldest row is backing off or whose row is already processing is not
admitted, including legacy processing rows without a lease key. Candidates for
each key are delivered sequentially, and a failed claim, send or completion
stops the remainder of that key's local batch for the drain. Every row still
needs its durable predecessor/claim check and broker acknowledgement; selection
does not own or publish successors.

Head discovery first checks at most 400 due-order candidates using the covering
due index. The due-order scan uses a literal pending status so PostgreSQL can
use the observed pending fraction when planning a prepared query. It probes
the earliest candidate for each distinct key and fetches payloads only if
200 eligible heads are found. A full 200-head page is the same first fair page as global discovery:
independent heads precede every same-key successor. If fewer than 200 heads are
found, discard that partial page and run the complete fallback, so blocked,
delayed or repeated keys cannot hide eligible work beyond the window. Keep the
queries separate: the fallback's estimated backlog cost must not trigger JIT
compilation on the bounded path. Claims and delivery still enforce ownership.

On PostgreSQL the fallback seeks directly to the first pending row of up to
64 distinct tenant/routing keys in the covering index. When it reaches the
64th key, it uses `DISTINCT ON` over the remaining key range. A separate
existence check skips that range scan entirely for shorter walks. The tail
scan uses the literal status to estimate the number of pending rows in
the remaining range. The 64-key limit bounds the number of index seeks. PostgreSQL reads the next key directly from the covering index, then
uses an ordered lateral lookup limited to 16 pending identities for each
eligible key. These limits also apply under the runtime tenant RLS policy.
H2 enumerates all key heads with `DISTINCT ON` and finds the prefix using a
sequence cutoff. Both selectors check due time after choosing the first
identity, so a delayed head blocks its due successors. They join payloads
only after the final 200-identity limit. Scalar status expressions preserve scoped member and processing-blocker lookups when
PostgreSQL statistics still describe an empty queue. The blocker subquery keeps
sequence/identity order with `OFFSET 0` so its existence check can use the
covering state/key index instead of scanning retained payloads. This also
covers legacy processing rows without a lease key. The identity breaks ties between equal legacy sequence numbers.
`IngestionOutboxClaimPostgresTest` covers retained hot-key history, a 20,000-key
burst with stale statistics, a 100,000-row pending backlog across 32 keys,
bounded payload fetches, independent-key discovery work, blocked candidate
windows, ordering, and receipt-preserving index upgrades.

For a PostgreSQL prefix claim, the publisher locks eligible followers and
checks each owned head once for competing claims and the earliest pending
predecessor outside the locked set. Only positions before that predecessor
can advance. The transaction verifies the updated identities and their order
before the publisher sends any records to Kafka.

V18 introduced ordered due and state/key indexes. V19 replaces the due index
with `idx_ingestion_outbox_due_covering` on
`(status,next_attempt_at,sequence_no,id,tenant_id,routing_key)` for covered
due-order lookups, including the bounded candidate window. Fallback discovery
uses the state/key index to deduplicate keys before applying global due order,
avoiding repeated probes of hot-key successors. The state/key index remains
`idx_ingestion_outbox_state_key_order` on
`(status,tenant_id,routing_key,sequence_no,id,next_attempt_at)`. V19 preserves
receipt data and the final index count; it does not change ordering or claims.

V20 removes V15's `idx_ingestion_outbox_key_sequence` on
`(tenant_id,routing_key,sequence_no)`. When statistics still report only
published rows after a new pending burst, PostgreSQL can prefer that shorter
index and filter status after reading retained history for every prefix
member. The existing state/key index covers these probes with status in the
index bounds. The regression fixture retains update churn and stale statistics
and checks both custom and generic plans for full prefix claims.
V20 drops one index without rewriting events, sequence values, or leases.
Schedule its ordinary transactional index drop after draining active database
transactions; the migration can wait for table locks. No historical rows or
delivery receipts need to be removed.

V21 replaces PostgreSQL's due and state/key indexes with active-row indexes
using `coalesce(status,'') <> 'PUBLISHED'`. Published evidence remains in the
table and retains identity, tenant and retention access paths. Queue queries
include the same predicate so generic plans can use these indexes; `coalesce`
also prevents stale all-published statistics from collapsing scoped key probes
into estimated-empty scans. The unique processing-key index excludes null keys
without changing lease uniqueness or legacy processing-row fences. H2 retains
the equivalent full indexes because it does not support partial indexes.

V21 builds replacements before retiring the old indexes in one migration
transaction. Schedule a maintenance window: ordinary index creation can block
writes and requires space for the replacements during the build. Deploy the
matching query changes with the migration; older binaries remain logically
compatible but cannot use these active-index predicates. No event, retry,
sequence, acknowledgement or lease is rewritten.

V27 scopes the four PostgreSQL maintenance indexes to pending age, active
claim timestamps, publication timestamps, and dead/discarded administration.
This keeps backlog growth from turning a routing-key lookup into a scan of
every pending entry for a tenant. The selector uses a scalar pending status
when seeking key heads, while metrics and the dead-letter view use their
fixed statuses to retain indexed reads with generic prepared plans.

The migration builds the replacement indexes before dropping their predecessors
in the same transaction. Schedule an ingestion write window for a large retained
outbox and allow temporary disk space for both sets of indexes. Existing
receipts and payloads remain readable across the upgrade. H2 keeps its existing
indexes.

V22–V24 decouple automatic maintenance eligibility from retained history,
with zero scale factors: vacuum becomes eligible after 200,000 dead tuples,
while analyze uses 250,000 modifications. V24 increases the earlier
50,000/100,000 thresholds because every claim and settlement creates a dead
version, repeatedly triggering scans of retained identity indexes. The separate budgets reduce
repeated identity-index scans and statistics rebuilds after small input bursts. V23 also removes the redundant event-only and
tenant/due indexes; the tenant/event unique index, tenant administration,
retention, claim recovery and active queue access paths remain available.
Index cleanup remains enabled and the table's vacuum cost limit is 1,000.
Partial indexes still accumulate dead entries as claims become published;
they require vacuum even when the live queue is empty. These thresholds do
not guarantee a cleanup interval: monitor `n_dead_tup`, `last_autovacuum`,
`pg_stat_progress_vacuum`, worker availability, maintenance I/O and queue query
buffer reads. The thresholds are operating defaults, not latency guarantees.
For an existing backlog of dead versions, schedule ordinary
`VACUUM (ANALYZE, INDEX_CLEANUP ON) t_ingestion_outbox` after migration, outside
a transaction. It preserves receipts and does not require `VACUUM FULL`.
Maintenance adds database I/O; deployment-specific tuning should preserve
regular index cleanup instead of increasing thresholds with history size.

V25 keeps due discovery ordered by `(status, next_attempt_at, sequence_no, id)`
and stores `tenant_id`/`routing_key` as `INCLUDE` payload. They are not trailing
seek keys: stale statistics could otherwise make each predecessor/ownership
probe scan the due index instead of seeking the separate routing-key index.
Due discovery remains covered, and all ordering, lease and retry predicates
are unchanged. This index replacement also requires a maintenance window and
temporary disk headroom; H2 retains its existing portable index definition.

New canonical-event and ingestion-outbox physical IDs use UUIDv7 so concurrent
inserts touch nearby primary-key pages. Existing IDs are not rewritten.
The collector's event ID and tenant/event uniqueness remain the replay
boundary, and database `sequence_no` remains the publication-order authority.
UUID timestamps are storage locality hints, not a cross-process ordering rule.

For a large PostgreSQL outbox upgrading from V18, prebuild the exact V19 index
with `CREATE INDEX CONCURRENTLY` outside a transaction, verify that it is valid,
then run migrations. V19 skips an existing index and removes the superseded
index. Otherwise schedule the index build in a maintenance window. Earlier
upgrades also execute the V16–V18 index builds; account for those intermediate
builds. Do not alter applied migration checksums, delete outbox history, or
reset delivery state to accelerate the upgrade.

The rendered Vector envelope contains a stable `source_id`. The request
credential still determines the tenant and trusted collector identity; body
metadata is only used to find the source inside that tenant. The server uses
the persisted `LogSource.parseRuleIds`, so changing a body field cannot select
another tenant's rules.

Malformed or over-budget event data is counted as a per-line parse rejection.
Built-in `parse.error`, fixed-format mismatches, and an explicit source rule
set with no successful match enter durable quarantine instead of becoming
accepted canonical events. A successful configured rule may repair a built-in
parse failure. The response increments `parseFailed` and `quarantined`, and
includes the line in `acknowledged` only after quarantine commits. Replay uses
the current parser and keeps still-invalid evidence pending. AUTO free text
and an unbound optional fallback rule that simply does not match stay valid.
Failure while reading the tenant-scoped source, parsing-rule, or reference-set
configuration is a dependency failure instead: the API returns HTTP 503 and
does not acknowledge the affected uncommitted batch. This distinction prevents
an outage in shared configuration data from being reported as successful ingest
with silently skipped events.

## Rule model

Create a rule with `POST /search-config/api/v1/parse-rules`:

```json
{
  "name": "nginx-auth",
  "sourceId": null,
  "format": "REGEX",
  "pattern": "user=(?<user>\\S+) src=(?<srcip>\\S+) status=(?<status>\\d+)",
  "mapping": [],
  "setFields": [],
  "filters": [
    {"type": "lowercase", "field": "user"},
    {"type": "convert", "field": "status", "to": "integer"},
    {"type": "set", "field": "event.category", "value": "authentication"}
  ],
  "enabled": true,
  "order": 10
}
```

Supported input formats are:

- `REGEX`: RE2/J named groups (`(?<srcip>...)`) or numeric groups with
  `mapping` entries (`group` -> `field`). Common aliases such as `user`,
  `src_ip`, and `srcip` are normalized to canonical ECS keys. Matching uses a
  linear-time engine with an 8,192-character pattern limit, 4,096-instruction
  compiled-program limit, and 262,144-character input limit. Java-only
  constructs such as backreferences, lookarounds, and atomic groups are not
  supported. Existing persisted rules using unsupported syntax are skipped by
  the ingestion pipeline until they are edited or replaced with a supported
  expression; review such rules before upgrading.
- `JSON`: object fields are flattened using dotted paths.
- `KV`: quoted and unquoted `key=value` fields.
- `SYSLOG`, `CEF`, and `LEEF`: the existing built-in parser is selected
  explicitly and can unwrap the Vector envelope before parsing `message`.
- `AUTO`: uses the built-in feature-based parser chain.

CEF uses seven pipe-delimited header fields followed by extensions. Header
`\|` and `\\` escapes are decoded; extension values continue until the next
unescaped `key=` boundary, so `msg=connection denied by policy dpt=80` retains
both the complete message and destination port. Extension `\=`, `\\`, `\n`,
and `\r` escapes are decoded. Numeric severity maps 0–3 to LOW, 4–6 to MEDIUM,
7–8 to HIGH, and 9–10 (or `Very-High`) to CRITICAL.

LEEF 1.0 has `LEEF:1.0|Vendor|Product|Version|EventID|attributes`; attributes
are separated by tabs, and `sev` is an attribute, not a header field. LEEF 2.0
adds a delimiter field before attributes, accepting a literal character or
hex such as `^`, `0x5E`, or `x09`. Values may contain spaces and equals signs.
The numeric severity scale increases toward 10. Unknown attributes retain a
`leef.` prefix. The former nonstandard Name/Severity header layout must be
converted at the producer. AUTO also unwraps CEF/LEEF inside Vector JSON
`message`, retaining the envelope's event identity.

RFC5424 parses PROCID, MSGID and structured data separately from MSG; SD
parameters are retained as `ecs["syslog.sd.<SD-ID>.<PARAM-NAME>"]`. Numeric
PROCID also populates `process.pid`, while other PROCID values remain in
`syslog.procid`. Syslog notice normalizes to MEDIUM. Malformed structured data
is a parse failure and follows the existing durable quarantine path.

RFC3164 and plain SSH auth timestamps lack a year and timezone. At ingestion,
the source's configured timezone (UTC if absent) and trusted receipt time
select the nearest valid date from the receipt year and its adjacent years.
English month names, padded single-digit days, leap days and New Year rollover
are supported; the normal future-skew guard still applies after inference.
This cannot disambiguate archival logs from arbitrary past years. For such
replays, supply an explicit ISO timestamp through the configured time field
or convert the producer to RFC5424. Preview retains the yearless source text;
year inference happens at the ingestion boundary.

`filters` is intentionally a bounded, deterministic subset of Logstash
filters. It supports `set`, `rename`, `copy`, `remove`/`delete`, `trim`,
`lowercase`, `uppercase`, and `convert` (`string`, `integer`, `long`,
`double`, or `boolean`). Unsupported filter types and invalid regular
expressions are rejected with HTTP 400 when the rule is saved.

Bind rules to a source with `PUT /search-config/api/v1/sources/{id}`:

```json
{
  "name": "nginx-access",
  "type": "FILE",
  "format": "AUTO",
  "path": "/var/log/nginx/access.log",
  "enabled": true,
  "parseRuleIds": ["nginx-auth"]
}
```

Rules in `parseRuleIds` run in the listed order and the first matching rule
wins. An empty list means that the persisted source format is used; enabled
global rules are only a sparse-event compatibility fallback. Both preview and
live ingest use the same `ParseRuleExecutor`. The local compiled-pipeline
cache holds at most 2,048 source/binding combinations; an evicted pipeline is
compiled again when needed. A local rule mutation invalidates its tenant's
cache immediately, while a change on another SEARCH replica is observed
within the configuration-cache TTL (60 seconds by default).
`SOCP_SEARCH_CONFIG_CACHE_TTL_MS` must be positive; zero cannot disable
cross-replica refresh.

The owning service limits each tenant to 512 effective parse rules, of which
at most 32 may be global (no `sourceId`), and rejects serialized rules above
64 KiB before database write. These limits bound the fallback scan and new
configuration growth; an older catalogue already over the limit stays
readable and editable so operators can reduce it. Global rules are fallback
candidates only for sparse events without explicit source bindings. A source
can bind up to 100 rule IDs and evaluates them in the configured order.

Parsing does not create an alert by itself. It supplies normalized fields such
as `fields.category`, `fields.src_ip`, `fields.user`, and the corresponding
`ecs.*` values. The existing Detection `RuleSpec.match` / `steps` conditions
then evaluate those fields and create alerts through the detection outbox.

Raw syslog and Vector JSON envelopes containing syslog preserve `process.name`
and normalize known applications into the Detection source vocabulary:
`sshd`/`sudo`/`su` become `auth`; `auditd`, `linux`, `edr`, and `falco` retain
their application category. Unknown applications remain `syslog`. RFC sshd
messages reuse the plain authentication parser for user, source IP and action.
This lets source-scoped routed rules receive the same dimensions with either
transport. The transport vendor remains `syslog`, and the authenticated
collector and tenant remain authoritative. Reprocessing historical records
with the same producer event IDs must respect the immutable-content contract;
source normalization changes can intentionally return a conflict on old IDs.

## Search runtime roles

`SOCP_SEARCH_RUNTIME_ROLE` selects one of three roles from the same
`search-config` artifact:

| Role | Default | Responsibility |
| --- | --- | --- |
| `all` | yes | Local compatibility mode with API and continuous workers |
| `api` | no | Management, normalization, queries, and transactional event/outbox writes |
| `worker` | no | Ingestion Outbox publication and Kafka-to-OpenSearch indexing |

The API and worker exchange events through the database and Ingestion Outbox.
An API acknowledgement means the event and publication intent committed; it
does not mean Kafka or OpenSearch completed. Production starts
`search-config-api` and `search-config-worker` from the same version. Gateway
traffic reaches only the API role, while Kafka consumer groups and Outbox
leases protect independently scaled workers. Both roles must share the same
transaction database and Kafka/OpenSearch contract.

Detection follows an analogous lifecycle boundary documented in
[Detection state semantics](detection-state-semantics.md#runtime-roles).

### Local hot-cache capacity

OpenSearch results are authoritative only after a complete search. Requests
set `allow_partial_search_results=false`; the reader also checks `timed_out`,
early termination, shard completion, and the hits response before accepting
HTTP 200 as success. This follows the
[OpenSearch search response contract](https://docs.opensearch.org/latest/api-reference/search-apis/search/).
Incomplete or malformed responses use the existing explicitly degraded local
cache path; if the cache is unavailable, the API returns 503. Interactive
results expose `degraded` and `source`, and exports retain the corresponding
`X-SOCP-Search-*` headers. Partial shards never become an authoritative empty
result or an apparently complete histogram.

The API role keeps only a bounded hot window; PostgreSQL and OpenSearch remain
durable. `SOCP_SEARCH_CACHE_MAX_BYTES_PER_TENANT` and
`SOCP_SEARCH_CACHE_MAX_BYTES_TOTAL` are estimated admission weights rather
than exact retained-heap measurements. Startup fails when the total budget is
smaller than the per-tenant budget.

An oversized event is persisted but skipped from the cache. Tenant admission
uses `SOCP_SEARCH_CACHE_MAX_TENANTS`; warm-up is paged and bounded by
`SOCP_SEARCH_CACHE_WARMUP_BATCH_SIZE`,
`SOCP_SEARCH_CACHE_WARMUP_MAX_EVENTS`, and
`SOCP_SEARCH_CACHE_MAX_CONCURRENT_WARMUPS`. JPA/object overhead and an
individual database row can still exceed their estimates, so these settings
are not an absolute JVM heap guarantee.

### PostgreSQL event-retention catch-up

Retention uses `t_search_event.created_at`, not the source timestamp. Rows
linked to `PENDING|PROCESSING|DEAD` Ingestion Outbox work remain protected.
Cleanup uses ordered `(created_at,id)` batches with `FOR UPDATE SKIP LOCKED`
and the V11 retention index.

One scheduler invocation may run several bounded rounds, controlled by
`SOCP_SEARCH_EVENT_CLEANUP_BATCH_SIZE`,
`SOCP_SEARCH_EVENT_CLEANUP_MAX_BATCHES`,
`SOCP_SEARCH_EVENT_CLEANUP_MAX_RUN_MS`, and
`SOCP_SEARCH_EVENT_CLEANUP_CATCHUP_PAUSE_MS`. These bounds keep catch-up from
turning into one long transaction or a tight loop against live ingest.

### Bounded ingress persistence batches

Canonical search events and their publication intents remain one atomic
transaction. The ingress commit uses JDBC batches of 32 and flushes both entity
sets before acknowledging the request. The session's previous batch setting is
restored afterward. New Outbox entities explicitly use `persist`, avoiding a
redundant existence query per assigned UUID. Existing identities still use the
bulk tenant-scoped lookup and content-conflict checks; duplicate delivery does
not create another intent. A failed Outbox batch rolls back the canonical event
batch and does not populate the search cache or trigger publication.
The PostgreSQL profile enables the driver's `reWriteBatchedInserts`: each
32-row JDBC insert batch reaches the server as a multi-row statement instead
of 32 separately executed inserts. The original transaction boundary and
same-key Outbox `sequence_no` enqueue order remain intact. This property is
specific to the PostgreSQL profile; the local H2 profile is unchanged.
The canonical event lookup keeps its tenant parameter in a scalar subquery.
For outbox replay checks on PostgreSQL, one query expands the distinct requested
event IDs and probes the tenant/event-ID index once per ID. It reads the stored
payload only for matched receipts. The same bounds apply to generic prepared
plans under tenant RLS. H2 retains the tenant-scoped `IN` lookup.

Outbox acknowledgement and retry updates keep the ID lookup separate from the
combined status/token fence. Batch claim and completion include tenant checks
inside that conditional fence, preventing a newly active tenant's stale
cardinality estimate from replacing the bounded ID lookup with a tenant-wide
scan. Batch predecessor probes include tenant, routing key and active status in
their index bounds, with the sequence bound for pending predecessors. Scalar
statuses and correlated subqueries preserve those lookups when statistics lag;
wrapping these statuses in conditional predicates would instead scan retained
history for every claim. The single-row fallback retains its conditional
status fences. Both paths recognize legacy processing claims with null lease
keys; claim tokens, cross-replica key ordering and broker acknowledgements
remain required.

### Ordered Outbox batches

The publisher groups each bounded Outbox selection by tenant and routing key.
A cohort contains at most 32 same-tenant keys, 16 rows per key and 200 rows in
total. Independent heads retain their existing batch path. Repeated keys reserve
contiguous prefixes in one transaction: first claim each key's head with its
unique `processing_key`, then claim its successors with the same token and a
null lease key. Followers must observe that exact anchor, no foreign processing
owner and no earlier pending predecessor, including the ID tie-break for legacy
sequence numbers. A missing, delayed or unclaimable predecessor blocks the
remaining pending suffix. Published/terminal predecessors need no new claim.
Followers lock only the bounded candidate identities and recheck their stored
tenant, key, sequence, attempt and due time before one server-side update. The
predecessor check excludes only those locked, eligible identities; missing or
ineligible pending rows still block every later candidate. Ownership receipts
must match the update count and form a contiguous prefix, or the transaction
rolls back including the head leases. The anchor check computes the expected
`processing_key` in a scalar subquery. This lets PostgreSQL probe the unique
lease index under tenant RLS before checking identity, tenant, key, status and token.
Stale statistics must not substitute a tenant-wide processing scan; correlated
checks retain `OFFSET 0` boundaries to prevent join expansion.

Each key sends in enqueue order and awaits the preceding Kafka acknowledgement
before submitting its successor. The durable prefix lease allows this without
a database commit between every send. Other keys can progress while one key's
receipt is pending. After all admitted receipts settle, acknowledged prefixes
complete in one transaction; a partial ownership receipt rolls that transaction
back. A failed receipt stops that key's remaining sends, and an unconfirmed
claim or completion blocks further selection for that key in the current drain.
A shared admission limit
allows 1–4 cohorts across all tenants to claim and complete concurrently
(`SOCP_INGEST_OUTBOX_COHORT_CONCURRENCY`, default 4);
capacity is acquired before a cohort claims any rows. Every admitted cohort is
joined before another selection or completion of the drain. Database batch size
is independent of configured submission concurrency (8 by default), shared by
all admitted cohorts. Those slots bound potentially blocking Kafka submission calls.
A submitted record releases its slot while its acknowledgement remains pending,
with at most 32 outstanding receipts per cohort and 128 across the publisher at the maximum four cohorts.
Ordered prefixes use 32 key runners per admitted cohort waiting for receipts,
so one cohort's blocked keys cannot occupy its sibling's receipt slots. Their
actual submission calls retain the same shared configured bound.
Claims preserve predecessor, attempt,
lease and unique processing-key checks; a failed claim transaction publishes
none of its rows.
All admitted receipts are joined before retry or finalization; only acknowledged
IDs are finalized by the cohort's tenant and claim token. Kafka callbacks only
complete receipts and never write database state.
Each prefix retains durable claim, ordered acknowledged sends and fenced finalization. Expired
drain deadlines or shutdown prevent waiting cohorts from acquiring claims and
spending attempts, while already admitted claims still settle. The separate 35-second
send admission budget starts before the claim transaction, so database latency
cannot extend it. Expiry also stops new sends within an already claimed prefix.
Each started record retains a 30-second acknowledgement timeout after the
transport's bounded metadata wait; successive sends do not restart the 35-second
admission budget. Late callbacks cannot reverse a timed-out receipt.
Expired admission or shutdown releases unsent claims through a fenced state update.
An unstarted publication uses a separate tenant/identity/token-fenced release:
it restores `PENDING` and returns the claim's reserved attempt without spending
the retry budget. Once publication starts, failures retain the normal retry
and exhaustion rules; a stale owner cannot return another owner's attempt.
Shutdown closes new admission; the active drain joins submitted receipts while
the process remains alive. The shutdown hook itself does not wait for that drain.
Process termination still relies on fenced stale-claim recovery and replay.
Token-aware, key-fenced publishers using Search V15 or newer recognize every
`PROCESSING` row, including followers with
null lease keys, so they cannot overtake a prefix during a rolling upgrade.
Recovery releases stale rows through the existing token-fenced retry path;
remaining processing followers continue to block the key until recovered.

`socp.ingestion.outbox.batch.duration` and `.items` use bounded
`operation=claim|finalize` and `outcome=success|failure` labels. They count
physical cohort calls, independently of per-event lifecycle counters.
Concurrent cohorts overlap these intervals; their cumulative durations must not
be interpreted as mutually exclusive drain wall time.

`socp.ingestion.kafka.duration` records cached timers with fixed
`operation=submit|ack` and `outcome=success|failure` labels. Submission measures
the producer call, including metadata/buffer waits. Acknowledgement measures
from submission entry through callback or timeout; these intervals overlap and
must not be added together. A successful submission alone does not mean the
broker acknowledged the record. Neither metric labels tenant or record IDs.
