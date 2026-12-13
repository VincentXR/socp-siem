package com.socp.search.config.service;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.socp.search.config.domain.SearchEvent;

import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;

/** Canonical identity helpers for the durable ingest boundary. */
public final class IngestionEventIdentity {

    private static final Set<String> TRANSIENT_FIELDS = Set.of("ingested_at", "event_time_generated");
    private static final String GENERATED_EVENT_TIME = "true";

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .findAndRegisterModules()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private IngestionEventIdentity() {
    }

    /**
     * Fingerprints event content without the producer identity.  This lets the
     * commit boundary distinguish a safe retry from identity reuse with a new
     * payload while keeping identical raw lines as separate events when their
     * event IDs differ.
     */
    public static String fingerprint(SearchEvent event) {
        if (event == null) throw new IllegalArgumentException("event is required");
        boolean generatedEventTime = event.fields() != null
                && GENERATED_EVENT_TIME.equalsIgnoreCase(event.fields().get("event_time_generated"));
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var output = new DigestOutputStream(OutputStream.nullOutputStream(), digest);
                 var json = MAPPER.createGenerator(output)) {
                // Match the historical sorted JSON keys so retries match fingerprints already in storage.
                json.writeStartObject();
                writeFields(json, "ecs", event.ecs());
                writeFields(json, "fields", event.fields());
                json.writeStringField("host", event.host());
                json.writeStringField("msg", event.msg());
                json.writeStringField("severity", event.severity());
                json.writeStringField("source", event.source());
                if (!generatedEventTime) {
                    json.writeStringField("timestamp", event.timestamp() == null ? null : event.timestamp().toString());
                }
                json.writeEndObject();
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        } catch (Exception serializationFailure) {
            throw new IllegalArgumentException("Cannot fingerprint event " + event.eventId(),
                    serializationFailure);
        }
    }

    /**
     * Computes the same content identity from an already persisted outbox
     * payload.  Outbox rows written by older versions are allowed to have a
     * different JSON map order, but they must still describe the same event.
     * Invalid payloads deliberately return {@code null} so the commit boundary
     * can fail closed instead of treating corrupt data as a safe retry.
     */
    public static String fingerprintPayload(String payload) {
        if (payload == null || payload.isBlank()) return null;
        try {
            return fingerprint(MAPPER.readValue(payload, SearchEvent.class));
        } catch (Exception invalidPayload) {
            return null;
        }
    }

    private static void writeFields(JsonGenerator json, String name,
                                    Map<String, String> values) throws IOException {
        json.writeObjectFieldStart(name);
        if (values != null && !values.isEmpty()) {
            String[] keys = values.keySet().toArray(String[]::new);
            Arrays.sort(keys);
            for (String key : keys) {
                if (!TRANSIENT_FIELDS.contains(key)) json.writeStringField(key, values.get(key));
            }
        }
        json.writeEndObject();
    }
}
