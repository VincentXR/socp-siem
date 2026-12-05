package com.socp.rule.engine;

import com.socp.rule.model.Alert;
import com.socp.rule.model.SecurityEvent;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable result of evaluating one canonical input event.
 *
 * <p>The result is the hand-off between rule calculation and durable result
 * commit. It carries the input position, executable rule versions, a
 * digest-only state diff, suppression information and a stable idempotency
 * key. State bytes and raw input remain in their respective recovery stores;
 * this envelope is safe to put on an alert outbox or an audit record.</p>
 */
public record DetectionResult(
        SecurityEvent event,
        InputPosition inputPosition,
        Map<String, String> ruleVersions,
        List<StateChange> stateChanges,
        List<Alert> candidates,
        List<Alert> alerts,
        SuppressionDecision suppression,
        String idempotencyKey) {

    public DetectionResult {
        Objects.requireNonNull(event, "event is required");
        inputPosition = inputPosition == null ? InputPosition.unknown() : inputPosition;
        ruleVersions = immutableMap(ruleVersions);
        stateChanges = stateChanges == null ? List.of() : List.copyOf(stateChanges);
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
        alerts = alerts == null ? List.of() : List.copyOf(alerts);
        suppression = suppression == null
                ? SuppressionDecision.none(candidates, alerts) : suppression;
        idempotencyKey = idempotencyKey == null || idempotencyKey.isBlank()
                ? event.scopedId() : idempotencyKey;
    }

    public boolean hasAlerts() {
        return !alerts.isEmpty();
    }

    public int suppressedCount() {
        return suppression.suppressedAlertIds().size();
    }

    /** Compact, raw-payload-free representation suitable for a journal column. */
    public Map<String, Object> auditSummary() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("inputEventId", event.id());
        Map<String, Object> position = new LinkedHashMap<>();
        position.put("topic", inputPosition.topic());
        position.put("partition", inputPosition.partition());
        position.put("offset", inputPosition.offset());
        out.put("inputPosition", position);
        out.put("ruleVersions", ruleVersions);
        out.put("stateChanges", stateChanges.stream().map(StateChange::auditSummary).toList());
        out.put("candidateAlertIds", alertIds(candidates));
        out.put("emittedAlertIds", alertIds(alerts));
        out.put("suppression", Map.of(
                "policy", suppression.policy(),
                "candidateCount", suppression.candidateCount(),
                "emittedCount", suppression.emittedCount(),
                "suppressedAlertIds", suppression.suppressedAlertIds()));
        out.put("idempotencyKey", idempotencyKey);
        return Map.copyOf(out);
    }

    /** Serialize the same audit contract without constructing per-event map trees. */
    public String auditJson() throws java.io.IOException {
        return auditJson(null);
    }

    /** Reuse only internally encoded fragments within this bounded commit. */
    public static List<String> auditJsonBatch(List<DetectionResult> results) throws java.io.IOException {
        if (results == null || results.size() > RuleEngine.MAX_COMMIT_EVENTS) {
            throw new IllegalArgumentException("bounded audit batch required");
        }
        var encoding = new AuditEncoding();
        var summaries = new ArrayList<String>(results.size());
        for (var result : results) summaries.add(result.auditJson(encoding));
        return List.copyOf(summaries);
    }

    private String auditJson(AuditEncoding encoding) throws java.io.IOException {
        var text = encoding == null ? new java.io.StringWriter() : encoding.writer();
        try (var json = com.socp.rule.util.Json.mapper().createGenerator(text)) {
            json.writeStartObject();
            json.writeStringField("inputEventId", Objects.requireNonNull(event.id()));
            json.writeObjectFieldStart("inputPosition");
            json.writeStringField("topic", inputPosition.topic());
            json.writeNumberField("partition", inputPosition.partition());
            json.writeNumberField("offset", inputPosition.offset());
            json.writeEndObject();
            if (encoding == null) json.writeObjectField("ruleVersions", ruleVersions);
            else {
                json.writeFieldName("ruleVersions");
                json.writeRawValue(encoding.versions(ruleVersions));
            }
            json.writeArrayFieldStart("stateChanges");
            for (StateChange change : stateChanges) {
                String cached = encoding == null ? null : encoding.unchanged(change);
                if (cached == null) writeStateChange(json, change);
                else json.writeRawValue(cached);
            }
            json.writeEndArray();
            json.writeObjectField("candidateAlertIds", alertIds(candidates));
            json.writeObjectField("emittedAlertIds", alertIds(alerts));
            json.writeObjectFieldStart("suppression");
            json.writeStringField("policy", suppression.policy());
            json.writeNumberField("candidateCount", suppression.candidateCount());
            json.writeNumberField("emittedCount", suppression.emittedCount());
            json.writeObjectField("suppressedAlertIds", suppression.suppressedAlertIds());
            json.writeEndObject();
            json.writeStringField("idempotencyKey", idempotencyKey);
            json.writeEndObject();
        }
        return encoding == null ? text.toString() : encoding.finish(text);
    }

    private static void writeStateChange(com.fasterxml.jackson.core.JsonGenerator json, StateChange change)
            throws java.io.IOException {
        json.writeStartObject();
        json.writeStringField("ruleId", change.ruleId());
        json.writeStringField("beforeDigest", change.beforeDigest());
        json.writeStringField("afterDigest", change.afterDigest());
        json.writeBooleanField("changed", change.changed());
        if (!"full-state-v1".equals(change.digestScope())) json.writeStringField("digestScope", change.digestScope());
        json.writeEndObject();
    }

    private static final class AuditEncoding {
        private static final int MAX_CHARS = 64 * 1024;
        private Map<String, String> versions;
        private String versionsJson;
        private final Map<StateChange, String> unchanged = new java.util.HashMap<>();
        private int unchangedChars;
        private java.io.StringWriter text = new java.io.StringWriter();

        java.io.StringWriter writer() {
            text.getBuffer().setLength(0);
            return text;
        }

        String finish(java.io.StringWriter writer) {
            String result = writer.toString();
            // Returned Strings own their bytes. Retain only a bounded scratch
            // buffer for the next event, never an oversized event's capacity.
            if (writer.getBuffer().capacity() > MAX_CHARS) text = new java.io.StringWriter();
            return result;
        }

        String versions(Map<String, String> current) throws java.io.IOException {
            if (current.equals(versions)) return versionsJson;
            String encoded = com.socp.rule.util.Json.mapper().writeValueAsString(current);
            // One version map and at most 64 unchanged fragments survive only
            // this call. Oversized fragments use normal encoding without caching.
            versions = encoded.length() <= MAX_CHARS ? current : null;
            versionsJson = versions == null ? null : encoded;
            return encoded;
        }

        String unchanged(StateChange change) throws java.io.IOException {
            if (change.changed()) return null;
            String cached = unchanged.get(change);
            if (cached != null) return cached;
            if (unchanged.size() >= 64 || unchangedChars >= MAX_CHARS) return null;
            var text = new java.io.StringWriter();
            try (var json = com.socp.rule.util.Json.mapper().createGenerator(text)) {
                writeStateChange(json, change);
            }
            String encoded = text.toString();
            if (encoded.length() <= MAX_CHARS - unchangedChars) {
                unchanged.put(change, encoded);
                unchangedChars += encoded.length();
            }
            return encoded;
        }
    }

    private static List<String> alertIds(List<Alert> source) {
        if (source == null || source.isEmpty()) return List.of();
        return source.stream().filter(Objects::nonNull).map(Alert::id)
                .filter(Objects::nonNull).toList();
    }

    private static Map<String, String> immutableMap(Map<String, String> source) {
        if (source == null || source.isEmpty()) return Map.of();
        for (var entry : source.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null) {
                Map<String, String> copy = new LinkedHashMap<>();
                source.forEach((key, value) -> {
                    if (key != null && !key.isBlank()) copy.put(key, value == null ? "" : value);
                });
                return Map.copyOf(copy);
            }
        }
        return Map.copyOf(source);
    }

    /** Kafka input identity; unknown values are represented by -1. */
    public record InputPosition(String topic, int partition, long offset) {
        public InputPosition {
            topic = topic == null || topic.isBlank() ? null : topic.trim();
            if (partition < -1) throw new IllegalArgumentException("partition must be -1 or non-negative");
            if (offset < -1) throw new IllegalArgumentException("offset must be -1 or non-negative");
            if ((partition == -1) != (offset == -1)) {
                throw new IllegalArgumentException("partition and offset must be known together");
            }
        }

        public static InputPosition unknown() {
            return new InputPosition(null, -1, -1);
        }

        public boolean known() {
            return partition >= 0 && offset >= 0;
        }
    }

    /** Digest-only before/after state evidence; state payloads stay in snapshots. */
    public record StateChange(String ruleId, String beforeDigest, String afterDigest, boolean changed,
                              String digestScope) {
        public StateChange(String ruleId, String beforeDigest, String afterDigest, boolean changed) {
            this(ruleId, beforeDigest, afterDigest, changed, "full-state-v1");
        }

        public StateChange {
            if (ruleId == null || ruleId.isBlank()) throw new IllegalArgumentException("ruleId is required");
            beforeDigest = normalizeDigest(beforeDigest);
            afterDigest = normalizeDigest(afterDigest);
            if (!"full-state-v1".equals(digestScope) && !"affected-keys-v1".equals(digestScope)
                    && !"affected-keys-merkle-v1".equals(digestScope)) {
                throw new IllegalArgumentException("unknown state digest scope");
            }
        }

        private Map<String, Object> auditSummary() {
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("ruleId", ruleId);
            summary.put("beforeDigest", beforeDigest);
            summary.put("afterDigest", afterDigest);
            summary.put("changed", changed);
            // Absence retains the historical full-state interpretation.
            if (!"full-state-v1".equals(digestScope)) summary.put("digestScope", digestScope);
            return Map.copyOf(summary);
        }

        private static String normalizeDigest(String digest) {
            return digest == null || digest.isBlank() ? "none" : digest;
        }
    }

    /** Result of suppression reservation, including the alert ids held back. */
    public record SuppressionDecision(String policy, int candidateCount, int emittedCount,
                                      List<String> suppressedAlertIds) {
        public SuppressionDecision {
            policy = policy == null || policy.isBlank() ? "NONE" : policy;
            if (candidateCount < 0 || emittedCount < 0 || emittedCount > candidateCount) {
                throw new IllegalArgumentException("invalid suppression counts");
            }
            suppressedAlertIds = suppressedAlertIds == null
                    ? List.of() : suppressedAlertIds.stream()
                    .filter(id -> id != null && !id.isBlank()).distinct().toList();
        }

        private static final SuppressionDecision EMPTY_NONE = new SuppressionDecision("NONE", 0, 0, List.of());
        private static final SuppressionDecision EMPTY_WINDOW = new SuppressionDecision("WINDOW", 0, 0, List.of());

        public static SuppressionDecision none(List<Alert> candidates, List<Alert> alerts) {
            if (size(candidates) == 0 && size(alerts) == 0) return EMPTY_NONE;
            return new SuppressionDecision("NONE", size(candidates), size(alerts), List.of());
        }

        public static SuppressionDecision window(List<Alert> candidates, List<Alert> alerts) {
            if (size(candidates) == 0 && size(alerts) == 0) return EMPTY_WINDOW;
            java.util.Set<String> emitted = alerts == null ? java.util.Set.of() : alerts.stream()
                    .filter(Objects::nonNull)
                    .map(Alert::id)
                    .filter(Objects::nonNull)
                    .collect(java.util.stream.Collectors.toSet());
            List<String> suppressed = new ArrayList<>();
            if (candidates != null) {
                for (Alert alert : candidates) {
                    if (alert != null && alert.id() != null && !emitted.contains(alert.id())) {
                        suppressed.add(alert.id());
                    }
                }
            }
            return new SuppressionDecision("WINDOW", size(candidates), size(alerts), suppressed);
        }

        private static int size(List<?> values) {
            return values == null ? 0 : values.size();
        }
    }

    /** Stable SHA-256 digest helper for the rule engine's state-diff builder. */
    public static String digest(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return "none";
        try {
            return java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception failure) {
            throw new IllegalStateException("unable to digest detection state", failure);
        }
    }

    /** Trace-safe event time accessor for adapters serializing the result. */
    public Instant eventTimestamp() {
        return event.timestamp();
    }
}
