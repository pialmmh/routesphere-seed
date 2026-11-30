package com.telcobright.seed.sessionflow.internal;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.telcobright.seed.sessionflow.spi.SessionJournal.Held;
import com.telcobright.seed.sessionflow.spi.SessionJournal.Leftover;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The reader of {@code FileSessionJournal} as it was at e3f74e8 (the pin of S6; 06ed720's is the same), FROZEN: what a jar before the fold reads of a file. */
final class TheReaderBefore {

    private static final ObjectMapper JSON = new ObjectMapper();

    private TheReaderBefore() {}

    private static final class Left {
        String records, firstRecords;
        final Map<String, Held> held = new LinkedHashMap<>();
        long handedOverAt, answeredAt, notedAt, reservedAt;
        double billedSec;
        boolean done;
    }

    static List<Leftover> leftoversOf(Path file) throws IOException {
        Map<String, Left> calls = new LinkedHashMap<>();
        for (String line : new String(Files.readAllBytes(file), StandardCharsets.UTF_8).split("\n")) if (!line.isBlank()) take(line, calls);
        List<Leftover> out = new ArrayList<>();
        for (Map.Entry<String, Left> c : calls.entrySet()) {
            Left l = c.getValue();
            if (l.done) continue;
            boolean handedOver = l.records != null;
            String records = handedOver ? l.records : l.firstRecords;
            if (records == null) continue;
            long last = Math.max(Math.max(l.handedOverAt, l.notedAt), l.reservedAt);
            out.add(new Leftover(c.getKey(), l.handedOverAt, records, l.answeredAt, l.billedSec, last, handedOver, new ArrayList<>(l.held.values())));
        }
        return out;
    }

    private static void take(String line, Map<String, Left> calls) {
        try {
            JsonNode n = JSON.readTree(line);
            Left l = calls.computeIfAbsent(n.path("id").asText(null), k -> new Left());
            switch (n.path("k").asText()) {
                case "a" -> { l.firstRecords = n.path("r").toString(); l.reservedAt = n.path("at").asLong(); }
                case "h" -> { Held h = heldOf(n.path("t")); l.held.put(h.reference(), h); l.reservedAt = n.path("at").asLong(); }
                case "u" -> l.held.remove(n.path("ref").asText());
                case "v" -> { l.records = n.path("r").toString(); l.handedOverAt = n.path("at").asLong(); }
                case "n" -> { l.answeredAt = n.path("ans").asLong(); l.billedSec = n.path("sec").asDouble(); l.notedAt = n.path("at").asLong(); }
                case "d" -> l.done = true;
                default -> throw new IllegalStateException("a line of no known kind: " + line);
            }
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("not JSON: " + line, e);
        }
    }

    private static Held heldOf(JsonNode t) {
        return new Held(t.path("tier").asInt(), t.path("root").asText(null), t.path("tenant").asText(null), t.path("partnerId").asInt(),
            t.path("account").isNumber() ? t.path("account").asLong() : null, t.path("uom").asText(null),
            t.path("amount").isMissingNode() || t.path("amount").isNull() ? BigDecimal.ZERO : t.path("amount").decimalValue(), t.path("ref").asText(null));
    }
}
