package com.telcobright.seed.sessionflow.internal;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.telcobright.seed.sessionflow.api.CdrEvent;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/** The CDR wire as JSON: one call = one array of its tier records, the leaf first. */
public final class CdrJson {

    private static final ObjectMapper JSON = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private static final TypeReference<List<CdrEvent>> TIERS = new TypeReference<>() {};

    private CdrJson() {}

    /** The Kafka value of one call. */
    public static String ofCall(List<CdrEvent> tiers) {
        try {
            return JSON.writeValueAsString(tiers);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("a CDR could not be written as JSON: " + e.getMessage(), e);
        }
    }

    public static List<CdrEvent> toCall(String json) {
        try {
            return JSON.readValue(json, TIERS);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("not a CDR array: " + e.getMessage(), e);
        }
    }

    /** The application's facts as the one JSON object of {@code additionalMetaData}. Null when there are none. */
    public static String ofMeta(Map<String, Object> meta) {
        if (meta == null || meta.isEmpty()) return null;
        try {
            return JSON.writeValueAsString(meta);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("the CDR's meta data could not be written as JSON: " + e.getMessage(), e);
        }
    }

    /**
     * I349 · The meta ({@code additionalMetaData}) with ONE top-level number set, every other character kept: the value of {@code key} at
     * depth 1 is found by the streaming parser's offsets (never a key of a nested object, never the text inside a string) and replaced by
     * {@code value}'s plain text — unless it already equals {@code value} BY VALUE, when its own digits stay. Absent: {@code ,"key":value}
     * before the closing brace (no comma in {@code {}}); a null or blank meta: the one-key object. A meta that is not one JSON object is
     * answered as it is. Never read into a map and written back: that changes digits ({@code 100.000000} → {@code 100.0}).
     */
    public static String withTopLevelNumber(String meta, String key, BigDecimal value) {
        String text = value.toPlainString();
        if (meta == null || meta.isBlank()) return "{\"" + key + "\":" + text + "}";
        Top top = topOf(meta, key);
        if (top == null) return meta;
        if (top.value() == null) return appended(meta, top, key, text);
        if (isNumber(top.value().token()) && new BigDecimal(top.value().text()).compareTo(value) == 0) return meta;
        return meta.substring(0, top.value().start()) + text + meta.substring(top.value().end());
    }

    /** I349 · The meta with a top-level WORD ({@code settle} = {@code OWED}) added when the key is absent; a meta that says it keeps its own. */
    public static String withTopLevelWord(String meta, String key, String word) {
        String text = "\"" + word + "\"";
        if (meta == null || meta.isBlank()) return "{\"" + key + "\":" + text + "}";
        Top top = topOf(meta, key);
        if (top == null || top.value() != null) return meta;
        return appended(meta, top, key, text);
    }

    /** One top-level value of the meta: its characters [start, end), its token, its text (null for an object or an array). */
    private record Span(int start, int end, JsonToken token, String text) {}

    /** The meta's one object: the key's value (null = absent), whether the object has no field, where its closing brace stands. */
    private record Top(Span value, boolean empty, int closing) {}

    private static Top topOf(String meta, String key) {
        try (JsonParser parser = JSON.getFactory().createParser(meta)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) return null;
            Span found = null;
            boolean empty = true;
            JsonToken token;
            while ((token = parser.nextToken()) == JsonToken.FIELD_NAME) {
                empty = false;
                String name = parser.currentName();
                JsonToken valueToken = parser.nextToken();
                int start = (int) parser.currentTokenLocation().getCharOffset();
                String text = null;
                if (valueToken == JsonToken.START_OBJECT || valueToken == JsonToken.START_ARRAY) parser.skipChildren();
                else text = parser.getText();                    // a string is read whole here, so the location below is its end
                int end = (int) parser.currentLocation().getCharOffset();
                if (found == null && key.equals(name)) found = new Span(start, end, valueToken, text);
            }
            if (token != JsonToken.END_OBJECT) return null;
            int closing = (int) parser.currentTokenLocation().getCharOffset();
            return parser.nextToken() == null ? new Top(found, empty, closing) : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static String appended(String meta, Top top, String key, String text) {
        return meta.substring(0, top.closing()) + (top.empty() ? "" : ",") + "\"" + key + "\":" + text + meta.substring(top.closing());
    }

    private static boolean isNumber(JsonToken token) {
        return token == JsonToken.VALUE_NUMBER_INT || token == JsonToken.VALUE_NUMBER_FLOAT;
    }
}
