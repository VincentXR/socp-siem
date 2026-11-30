package com.socp.search.config.service;

import com.socp.platform.tenant.context.TenantContext;
import com.socp.rule.partition.DetectionRoutingKey;
import com.socp.rule.time.EventTimePolicy;
import com.socp.rule.time.SourceEventTimePolicy;
import com.socp.search.config.parser.CanonicalEvent;
import com.socp.search.config.parser.ParserRegistry;
import com.socp.search.config.domain.SearchEvent;
import com.socp.search.config.config.SearchRuntimeRole;
import com.socp.search.config.persistence.store.ParseRuleStore;
import com.socp.search.config.persistence.store.ReferenceSetStore;
import com.socp.search.config.schema.CanonicalEventSchema;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Converts one vendor/raw log line into the canonical search/detection event contract. */
@Component
@SearchRuntimeRole(SearchRuntimeRole.Role.API)
public class IngestEventNormalizer {

    /** Keep attacker-controlled parser output from creating unbounded maps. */
    private static final int MAX_NORMALIZED_FIELDS = 512;
    private static final int MAX_INDEXED_DIMENSION_CHARS = 255;
    private static final java.util.regex.Pattern RFC3164_TIME = java.util.regex.Pattern.compile(
            "[A-Z][a-z]{2}\\s+\\d{1,2} \\d{2}:\\d{2}:\\d{2}");
    private static final DateTimeFormatter RFC3164_DATE = DateTimeFormatter
            .ofPattern("uuuu MMM d HH:mm:ss", java.util.Locale.ENGLISH)
            .withResolverStyle(java.time.format.ResolverStyle.STRICT);
    private static final DateTimeFormatter SPACE_LOCAL_DATE_TIME = new DateTimeFormatterBuilder()
            .appendPattern("yyyy-MM-dd HH:mm:ss")
            .optionalStart().appendFraction(java.time.temporal.ChronoField.NANO_OF_SECOND, 0, 9, true)
            .optionalEnd().toFormatter();

    private final ReferenceSetStore referenceSets;
    private final ParserRegistry parsers;
    private final IngestSourceResolver sourceResolver;
    private final ParsePipelineResolver pipelineResolver;
    private final SourceEventTimePolicy sourceEventTimePolicy;
    private final Clock clock;

    @Autowired
    public IngestEventNormalizer(ReferenceSetStore referenceSets,
                                 ParserRegistry parsers, IngestSourceResolver sourceResolver,
                                 ParsePipelineResolver pipelineResolver,
                                 @Value("${socp.ingest.event-time.enabled:true}") boolean eventTimeCheckEnabled,
                                 @Value("${socp.ingest.event-time.max-future-skew:30s}") String maxFutureSkew) {
        this(referenceSets, parsers, sourceResolver, pipelineResolver,
                new SourceEventTimePolicy(eventTimeCheckEnabled, EventTimePolicy.parseDuration(maxFutureSkew)),
                Clock.systemUTC());
    }

    public IngestEventNormalizer(ReferenceSetStore referenceSets,
                                 ParserRegistry parsers, IngestSourceResolver sourceResolver,
                                 ParsePipelineResolver pipelineResolver) {
        this(referenceSets, parsers, sourceResolver, pipelineResolver,
                SourceEventTimePolicy.defaults(), Clock.systemUTC());
    }

    IngestEventNormalizer(ReferenceSetStore referenceSets,
                          ParserRegistry parsers, IngestSourceResolver sourceResolver,
                          ParsePipelineResolver pipelineResolver,
                          SourceEventTimePolicy sourceEventTimePolicy, Clock clock) {
        this.referenceSets = referenceSets;
        this.parsers = parsers;
        this.sourceResolver = sourceResolver;
        this.pipelineResolver = pipelineResolver;
        this.sourceEventTimePolicy = sourceEventTimePolicy;
        this.clock = clock;
    }

    /** Source-compatible constructor for tests that exercise only normalization. */
    public IngestEventNormalizer(ParsePreviewService preview, ParseRuleStore parseRules,
                                 ReferenceSetStore referenceSets, ParserRegistry parsers) {
        this(referenceSets, parsers, null, null);
    }

    NormalizedEvent normalize(String line, String collectorHint) {
        return normalize(line, collectorHint, null, null);
    }

    /**
     * Normalize one line with an optional request-scoped identity fallback.
     * Producer supplied event IDs remain authoritative.  When a collector
     * sends an HTTP Idempotency-Key, the pipeline passes a stable key per
     * batch line so a retry cannot create a second event ID; a missing key
     * intentionally keeps the historical random-ID behaviour.
     */
    NormalizedEvent normalize(String line, String collectorHint, String fallbackEventId) {
        return normalize(line, collectorHint, fallbackEventId, null);
    }

    /**
     * Batch-scoped entry point: the caller supplies the lookup-table snapshot shared by every
     * line of one ingest request, so the tenant catalogue is read once per request instead of
     * once per event and once per enriched field.
     */
    NormalizedEvent normalize(String line, String collectorHint, String fallbackEventId,
                              ReferenceSetStore.Snapshot lookups) {
        return normalizeResolved(line, collectorHint, fallbackEventId, lookups, sourceContext(line, collectorHint));
    }

    NormalizedEvent normalizeResolved(String line, String collectorHint, String fallbackEventId,
                                      ReferenceSetStore.Snapshot lookups, IngestSourceContext sourceContext) {
        Instant receivedAt = clock.instant();
        ReferenceSetStore.Snapshot enrichment = lookups != null ? lookups : lookupSnapshot();
        Map<String, String> parsed = sourceContext == null
                ? parsers.parse(line, collectorHint)
                : parsers.parse(line, sourceContext.format(), null);
        Map<String, String> canonical = new LinkedHashMap<>(parsed == null ? Map.of() : parsed);
        if (canonical.size() > MAX_NORMALIZED_FIELDS) {
            throw new IngestParseException("event contains too many fields (max "
                    + MAX_NORMALIZED_FIELDS + ")");
        }
        String rawLog = canonical.getOrDefault(CanonicalEvent.EVENT_MESSAGE, line);

        if (pipelineResolver != null && sourceContext != null) {
            ParsePipelineResolver.Result parsedByRule = pipelineResolver.apply(
                    sourceContext, line, rawLog, isSparseBase(canonical));
            if (parsedByRule.matched()) {
                // An explicitly configured parser can repair a failed built-in parse.
                canonical.remove("parse.error");
                canonical.remove("parse.error.kind");
                canonical.putAll(parsedByRule.fields());
                if (parsedByRule.ruleId() != null && !parsedByRule.ruleId().isBlank()) {
                    canonical.put("parse_rule_id", parsedByRule.ruleId());
                }
                rawLog = canonical.getOrDefault(CanonicalEvent.EVENT_MESSAGE, rawLog);
            }
            if (parsedByRule.error() != null && !parsedByRule.error().isBlank()) {
                canonical.put("parse.error", parsedByRule.error());
            }
        }

        String parseError = canonical.get("parse.error");
        if (parseError != null && !parseError.isBlank()) {
            throw new IngestParseException(parseError);
        }

        if (sourceContext != null && sourceContext.resolved()
                && sourceContext.sourceId() != null && !sourceContext.sourceId().isBlank()) {
            canonical.put("source_id", sourceContext.sourceId());
        }

        com.socp.rule.partition.DetectionDelivery.quarantineInputMetadata(canonical);
        com.socp.rule.partition.DetectionDelivery.quarantineField(canonical, "ingested_at");
        com.socp.rule.partition.DetectionDelivery.quarantineField(canonical, "event_time_generated");
        Map<String, Object> fields = new LinkedHashMap<>();
        Map<String, String> ecs = new LinkedHashMap<>();
        canonical.forEach((key, value) -> {
            if (key.contains(".")) ecs.put(key, value);
            else fields.put(key, value);
        });
        bridge(fields, canonical);
        // A collector identity obtained from the authenticated request is
        // authoritative. Never let an untrusted body field relabel the
        // source or its per-collector accounting.
        if (collectorHint != null && !collectorHint.isBlank()) {
            fields.put("collector", collectorHint);
        }
        enrich(fields, enrichment);
        // Carry an immutable ingress receipt time through every durable stage so
        // queue age and end-to-end latency can be measured without relying on
        // wall-clock timestamps generated by downstream consumers.
        fields.put("ingested_at", receivedAt.toString());

        String source = pick(fields, "source", "type", "app", "vendor");
        String category = canonical.get(CanonicalEvent.EVENT_CATEGORY);
        if ((source.isBlank() || "sshd".equalsIgnoreCase(source))
                && "authentication".equalsIgnoreCase(category)) source = "auth";
        String host = pick(fields, "host", "hostname", "device", CanonicalEvent.HOST_NAME);
        source = source.isBlank() ? "unknown" : source;
        host = host.isBlank() ? "unknown" : host;
        requireIndexedDimensionLength("source", source);
        requireIndexedDimensionLength("host", host);
        // Keep the producer-side envelope inside the canonical severity
        // vocabulary. Vendor parsers commonly emit WARN/WARNING, ERROR, or
        // DEBUG; forwarding those values unchanged would make the Kafka
        // event valid JSON but reject it at the OpenSearch schema boundary.
        String severity = normalizeSeverity(pick(fields, "severity", "level", CanonicalEvent.EVENT_SEVERITY));
        fields.put("severity", severity);
        String eventId = firstNonBlank(canonical.get("eventId"), canonical.get("event.id"),
                canonical.get("id"), fields.get("eventId"), fields.get("event_id"));
        if (eventId == null) {
            String position = stableCollectorPosition(canonical);
            if (position != null) {
                String collector = firstNonBlank(collectorHint, canonical.get("collector"),
                        canonical.get("collector_tag"), canonical.get("collectorTag"));
                eventId = stableEventId("position|" + (collector == null ? "unknown" : collector)
                        + "|" + position);
            } else {
                eventId = fallbackEventId == null || fallbackEventId.isBlank()
                        ? UUID.randomUUID().toString() : stableEventId(fallbackEventId);
            }
        }
        requireIndexedDimensionLength("eventId", eventId);

        // Tenant identity comes from the authenticated request context, never
        // from a JSON field supplied by the collector.  Overwrite a spoofed
        // tenant_id before persistence, routing, and downstream publication.
        fields.put("tenant_id", tenant());
        Map<String, String> routingFields = stringValues(fields);
        fields.put("detection_routing_field", DetectionRoutingKey.field(source, host, routingFields));
        fields.put("detection_routing_value", DetectionRoutingKey.value(source, host, routingFields));

        String configuredTimeField = sourceContext == null ? null
                : firstNonBlank(sourceContext.timeField());
        String timestampValue = configuredTimeField == null
                ? firstNonBlank(canonical.get("event_time"), canonical.get("timestamp"),
                    canonical.get("@timestamp"), canonical.get("time"))
                : firstNonBlank(canonical.get(configuredTimeField));
        boolean configuredTimestampPresent = configuredTimeField != null && timestampValue != null;
        Instant eventTimestamp = parseTimestamp(timestampValue,
                sourceContext == null ? null : sourceContext.timezone(), configuredTimestampPresent, receivedAt);
        boolean generatedEventTime = eventTimestamp == null;
        if (generatedEventTime) eventTimestamp = receivedAt;
        try {
            sourceEventTimePolicy.validate(eventTimestamp, receivedAt);
        } catch (IllegalArgumentException invalidTime) {
            // The batch pipeline persists the original line in parse-failure
            // quarantine before acknowledging it; it never advances rule state.
            throw new IngestParseException(invalidTime.getMessage());
        }
        if (generatedEventTime) {
            // The event-time value remains useful for online detection, while
            // the marker lets the durable identity ignore a different retry
            // clock reading when the producer did not supply event time.
            fields.put("event_time_generated", "true");
        } else {
            fields.remove("event_time_generated");
        }
        if (fields.size() > MAX_NORMALIZED_FIELDS) {
            throw new IngestParseException("normalized event contains too many fields (max "
                    + MAX_NORMALIZED_FIELDS + ")");
        }

        SearchEvent event = new SearchEvent(eventId,
                eventTimestamp,
                source, host,
                severity.toUpperCase(java.util.Locale.ROOT), rawLog,
                Map.copyOf(stringValues(fields)), Map.copyOf(ecs));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("schemaVersion", CanonicalEventSchema.CURRENT);
        payload.put("eventId", event.eventId());
        payload.put("tenantId", tenant());
        payload.put("source", event.source());
        payload.put("host", event.host());
        payload.put("severity", event.severity());
        payload.put("msg", event.msg());
        payload.put("timestamp", event.timestamp().toString());
        payload.put("fields", fields);
        if (!ecs.isEmpty()) payload.put("ecs", ecs);
        return new NormalizedEvent(event, payload, collector(fields, collectorHint),
                sourceContext != null && sourceContext.resolved() ? sourceContext.sourceId() : null);
    }

    IngestSourceContext sourceContext(String line, String collectorHint) {
        return sourceResolver == null ? null : sourceResolver.resolve(line, collectorHint);
    }

    String parserVersion(String line, String collectorHint) {
        return pipelineResolver == null ? "builtin" : parserVersion(sourceContext(line, collectorHint));
    }

    String parserVersion(IngestSourceContext source) {
        return source == null || pipelineResolver == null ? "builtin" : pipelineResolver.version(source);
    }

    private static String stableEventId(String fallbackEventId) {
        String value = fallbackEventId.trim();
        if (value.length() > 512) value = value.substring(0, 512);
        return UUID.nameUUIDFromBytes(value.getBytes(StandardCharsets.UTF_8)).toString();
    }

    /** Prefer a collector's durable position over hashing the log body. */
    private static String stableCollectorPosition(Map<String, String> canonical) {
        String topic = firstNonBlank(canonical.get("topic"), canonical.get("source.topic"),
                canonical.get("kafka_topic"));
        String partition = firstNonBlank(canonical.get("partition"), canonical.get("source.partition"),
                canonical.get("kafka_partition"));
        String offset = firstNonBlank(canonical.get("offset"), canonical.get("source.offset"),
                canonical.get("kafka_offset"));
        if (topic != null && partition != null && offset != null) {
            return "kafka|" + topic + "|" + partition + "|" + offset;
        }

        String file = firstNonBlank(canonical.get("file"), canonical.get("file_path"),
                canonical.get("source.file"), canonical.get("log.file.path"));
        if (file != null && offset != null) return "file|" + file + "|" + offset;

        String batch = firstNonBlank(canonical.get("batch_id"), canonical.get("batchId"),
                canonical.get("ingest_batch_id"));
        String line = firstNonBlank(canonical.get("line_number"), canonical.get("lineNumber"),
                canonical.get("batch_line"));
        if (batch != null && line != null) return "batch|" + batch + "|" + line;
        return null;
    }

    private static boolean isSparseBase(Map<String, String> canonical) {
        int fields = 0;
        int ecs = 0;
        for (String key : canonical.keySet()) {
            if (isTransportMetadata(key)) continue;
            if (CanonicalEvent.EVENT_MESSAGE.equals(key)) continue;
            if (key.contains(".")) ecs++;
            else fields++;
        }
        return fields <= 1 && ecs <= 1;
    }

    private static boolean isTransportMetadata(String key) {
        return "source_id".equals(key) || "collector_tag".equals(key)
                || "parse_format".equals(key) || "parse_rule_ids".equals(key);
    }

    /** Tenant lookup tables for one ingest request; never cached across requests. */
    ReferenceSetStore.Snapshot lookupSnapshot() {
        return referenceSets == null ? ReferenceSetStore.Snapshot.EMPTY : referenceSets.snapshot();
    }

    private static void enrich(Map<String, Object> fields, ReferenceSetStore.Snapshot lookups) {
        for (String key : List.of("src_ip", "ip", "user", "host", "dst_ip")) {
            Object value = fields.get(key);
            if (value == null) continue;
            List<String> hits = lookups.matchedSets(String.valueOf(value));
            if (hits.isEmpty()) continue;
            fields.put("watchlist", String.join(",", hits));
            if (hits.stream().anyMatch(hit -> hit.contains("封禁"))) fields.put("blocked", "true");
            if (hits.stream().anyMatch(hit -> hit.contains("核心资产"))) fields.put("asset_critical", "true");
            if (hits.stream().anyMatch(hit -> hit.contains("关键人员"))) fields.put("user_vip", "true");
        }
    }

    private static void bridge(Map<String, Object> fields, Map<String, String> canonical) {
        putIfAbsent(fields, "src_ip", canonical.get(CanonicalEvent.SOURCE_IP));
        putIfAbsent(fields, "dst_ip", canonical.get(CanonicalEvent.DESTINATION_IP));
        putIfAbsent(fields, "src_port", canonical.get(CanonicalEvent.SOURCE_PORT));
        putIfAbsent(fields, "dst_port", canonical.get(CanonicalEvent.DESTINATION_PORT));
        putIfAbsent(fields, "user", canonical.get(CanonicalEvent.USER_NAME));
        putIfAbsent(fields, "host", canonical.get(CanonicalEvent.HOST_NAME));
        putIfAbsent(fields, "msg", canonical.get(CanonicalEvent.EVENT_MESSAGE));
        putIfAbsent(fields, "severity", canonical.get(CanonicalEvent.EVENT_SEVERITY));
        putIfAbsent(fields, "action", canonical.get(CanonicalEvent.EVENT_ACTION));
        putIfAbsent(fields, "category", canonical.get(CanonicalEvent.EVENT_CATEGORY));
        putIfAbsent(fields, "process", canonical.get(CanonicalEvent.PROCESS_NAME));
        putIfAbsent(fields, "pid", canonical.get(CanonicalEvent.PROCESS_PID));
    }

    private static void putIfAbsent(Map<String, Object> values, String key, Object value) {
        if (value != null && values.get(key) == null) values.put(key, value);
    }

    private static Map<String, String> stringValues(Map<String, Object> fields) {
        Map<String, String> values = new LinkedHashMap<>();
        fields.forEach((key, value) -> {
            if (value != null) values.put(key, String.valueOf(value));
        });
        return values;
    }

    private static String pick(Map<String, Object> fields, String... keys) {
        for (String key : keys) {
            if (fields.get(key) != null) return String.valueOf(fields.get(key));
        }
        return "";
    }

    private static String firstNonBlank(Object... values) {
        for (Object candidate : values) {
            if (candidate == null) continue;
            String value = String.valueOf(candidate);
            if (!value.isBlank() && !"null".equalsIgnoreCase(value)) return value;
        }
        return null;
    }

    private static String normalizeSeverity(String value) {
        String normalized = value == null ? "" : value.trim().toUpperCase(java.util.Locale.ROOT);
        return switch (normalized) {
            case "CRITICAL", "ALERT", "EMERGENCY" -> "CRITICAL";
            case "HIGH", "ERROR", "ERR" -> "HIGH";
            case "MEDIUM", "WARN", "WARNING", "NOTICE" -> "MEDIUM";
            case "LOW", "DEBUG", "TRACE" -> "LOW";
            case "INFO", "INFORMATIONAL", "INFORMATION" -> "INFO";
            default -> "INFO";
        };
    }

    private static Instant parseTimestamp(String value, String timezone, boolean strict, Instant receivedAt) {
        if (value == null || value.isBlank()) return null;
        ZoneId zone;
        try {
            zone = ZoneId.of(firstNonBlank(timezone) == null ? "UTC" : timezone.trim());
        } catch (java.time.DateTimeException invalidZone) {
            throw new IngestParseException("configured event timezone is invalid");
        }
        if (RFC3164_TIME.matcher(value).matches()) {
            // RFC3164 has neither year nor timezone. Choose the nearest valid
            // adjacent year in the source timezone, then apply the usual future
            // skew guard. Long archival replays must supply an explicit year.
            int year = receivedAt.atZone(zone).getYear();
            Instant nearest = null;
            for (int candidateYear = year - 1; candidateYear <= year + 1; candidateYear++) {
                try {
                    Instant candidate = LocalDateTime.parse(candidateYear + " " + value.replaceAll("\\s+", " "), RFC3164_DATE)
                            .atZone(zone).toInstant();
                    if (nearest == null || java.time.Duration.between(receivedAt, candidate).abs()
                            .compareTo(java.time.Duration.between(receivedAt, nearest).abs()) < 0) nearest = candidate;
                } catch (java.time.DateTimeException invalidDate) {
                    // A leap day can be valid in one of the adjacent years only.
                }
            }
            if (nearest == null) throw new IngestParseException("invalid RFC3164 timestamp");
            return nearest;
        }
        try {
            return Instant.parse(value);
        } catch (java.time.format.DateTimeParseException notInstant) {
            try {
                return Instant.from(DateTimeFormatter.ISO_OFFSET_DATE_TIME.parse(value));
            } catch (java.time.DateTimeException notOffset) {
                try {
                    return ZonedDateTime.parse(value, DateTimeFormatter.ISO_ZONED_DATE_TIME).toInstant();
                } catch (java.time.DateTimeException notZoned) {
                    try {
                        return LocalDateTime.parse(value, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                                .atZone(zone).toInstant();
                    } catch (java.time.DateTimeException notIsoLocal) {
                        try {
                            return LocalDateTime.parse(value, SPACE_LOCAL_DATE_TIME)
                                    .atZone(zone).toInstant();
                        } catch (java.time.DateTimeException invalid) {
                            if (strict) {
                                throw new IngestParseException("configured event time field contains an invalid timestamp");
                            }
                            return null;
                        }
                    }
                }
            }
        }
    }

    private static String collector(Map<String, Object> fields, String fallback) {
        if (fallback != null && !fallback.isBlank()) return fallback;
        Object collector = fields.get("collector");
        return collector == null || String.valueOf(collector).isBlank()
                ? "unknown" : String.valueOf(collector);
    }

    private static void requireIndexedDimensionLength(String field, String value) {
        if (value != null && value.length() > MAX_INDEXED_DIMENSION_CHARS) {
            throw new IngestParseException(field + " exceeds "
                    + MAX_INDEXED_DIMENSION_CHARS + " characters");
        }
    }

    private static String tenant() {
        return TenantContext.require();
    }

    record NormalizedEvent(SearchEvent event, Map<String, Object> payload, String collector, String sourceId) {
        NormalizedEvent(SearchEvent event, Map<String, Object> payload, String collector) {
            this(event, payload, collector, null);
        }
    }
}
