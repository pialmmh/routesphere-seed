package com.telcobright.seed.sessionflow.internal;

import com.telcobright.seed.sessionflow.spi.SessionJournal.Held;
import com.telcobright.seed.sessionflow.spi.SessionJournal.Leftover;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * I348 · The journal of the sessions in the air under sessions that live for days: the open lines are folded (one first line, one reserve line
 * a reference), what the next start reads is equal to the digit — by this reader and by the reader of the jar before
 * ({@link TheReaderBefore}) —, and the open lines alone never make every end write the file again.
 */
class FileSessionJournalFoldTest {

    private static final long NEVER = Long.MAX_VALUE, MINUTE = 60_000, T0 = 1_795_211_731_692L;
    private static final String RECORDS = "[{\"tenant\":\"btcl\",\"callId\":\"x\",\"packageAmount\":0}]";

    @TempDir Path dir;

    private static Held held(String id, int tier, String amount, String reference) {
        return new Held(tier, "btcl", tier == 0 ? "btcl" : "res_" + tier, 7 + tier, 9201L + tier, "TF_min", new BigDecimal(amount), reference);
    }

    private static List<String> lines(Path file) throws IOException { return Files.readAllLines(file, StandardCharsets.UTF_8); }

    /** What the next start reads of the file as it is now: its own copy, the journal still open. */
    private List<Leftover> theNextStartReads(Path file) throws IOException {
        Path copy = Files.createTempFile(dir, "read", ".jsonl");
        Files.write(copy, Files.readAllBytes(file));
        try (Closing j = new Closing(new FileSessionJournal(copy))) { return j.journal.leftovers(); }
    }

    private record Closing(FileSessionJournal journal) implements AutoCloseable {
        @Override public void close() { journal.close(); }
    }

    @Test
    void row1_aSessionRenewedForAWeek_isOneReserveLine_whenTheFileIsWrittenAgain() throws Exception {
        Path file = dir.resolve("week.jsonl");
        FileSessionJournal j = new FileSessionJournal(file, 64 * 1024);
        for (int i = 0; i < 7 * 1440; i++) j.reserved("paid", T0 + i * MINUTE, RECORDS, held("paid", 0, "1", "paid#L0"));
        j.reserved("short", T0, RECORDS, held("short", 0, "1", "short#L0"));
        j.done("short");

        assertThat(lines(file)).as("the first line and the last reserve").hasSize(2);
        assertThat(lines(file).get(1)).contains("\"k\":\"h\"").contains("\"at\":" + (T0 + (7 * 1440 - 1) * MINUTE));
        Leftover left = theNextStartReads(file).get(0);
        assertThat(left.reserves()).containsExactly(held("paid", 0, "1", "paid#L0"));
        assertThat(left.lastAtMs()).isEqualTo(T0 + (7 * 1440 - 1) * MINUTE);
        assertThat(left.handedOver()).isFalse();
        assertThat(j.inTheAir()).isEqualTo(1);
        j.close();
    }

    @Test
    void row2_foldedOrNot_theNextStartReadsTheSame_byThisReaderAndByTheOneBefore() throws Exception {
        int sessions = 0, sameCount = 0;
        for (int seed = 0; seed < 400; seed++) {
            Path whole = dir.resolve("whole-" + seed), folded = dir.resolve("folded-" + seed);
            FileSessionJournal a = new FileSessionJournal(whole, NEVER), b = new FileSessionJournal(folded, 1);
            Random r = new Random(seed);
            for (int step = 0; step < 60; step++) {
                String id = "s" + r.nextInt(4);
                int kind = r.nextInt(10), tier = r.nextInt(3), tryNo = 1 + r.nextInt(2);
                long at = T0 + step * 1000L;
                String reference = id + "#" + tryNo + "#L" + tier;
                for (FileSessionJournal j : List.of(a, b)) {
                    if (kind < 6) j.reserved(id, at, RECORDS, held(id, tier, "1." + step, reference));
                    else if (kind < 8) j.released(id, reference);
                    else if (kind == 8 && seed % 3 == 0) j.handedOver(id, at, "[{\"tenant\":\"btcl\",\"step\":" + step + "}]");
                    else j.noted(id, at, T0, step);
                }
                if (r.nextInt(8) == 0) for (FileSessionJournal j : List.of(a, b)) { j.reserved("e" + step, at, RECORDS, held("e", 0, "1", "e" + step + "#L0")); j.done("e" + step); }
            }
            for (FileSessionJournal j : List.of(a, b)) { j.reserved("last", T0, RECORDS, held("last", 0, "1", "last#L0")); j.done("last"); }
            List<Leftover> wanted = TheReaderBefore.leftoversOf(whole);
            assertThat(theNextStartReads(whole)).as("seed %d: this reader, the whole file", seed).isEqualTo(wanted);
            assertThat(byId(theNextStartReads(folded))).as("seed %d: this reader, the folded file", seed).isEqualTo(byId(wanted));
            assertThat(byId(TheReaderBefore.leftoversOf(folded))).as("seed %d: the reader before, the folded file", seed).isEqualTo(byId(wanted));
            sessions += wanted.size();
            if (Files.size(folded) < Files.size(whole)) sameCount++;
            a.close();
            b.close();
        }
        assertThat(sessions).as("the rows had sessions to read").isGreaterThan(1000);
        assertThat(sameCount).as("the folded files were really shorter").isEqualTo(400);
    }

    private static List<Leftover> byId(List<Leftover> all) { return all.stream().sorted(java.util.Comparator.comparing(Leftover::callId)).toList(); }

    @Test
    void row3_aJournalOfTheJarBefore_isReadAsItWasRead_keptOpen_andFoldedAtTheFirstRewrite() throws Exception {
        Path file = dir.resolve("before.jsonl");
        List<String> old = new ArrayList<>(List.of("{\"k\":\"a\",\"id\":\"p1\",\"at\":" + T0 + ",\"r\":" + RECORDS + "}"));
        for (int i = 0; i < 300; i++) old.add("{\"k\":\"h\",\"id\":\"p1\",\"at\":" + (T0 + i * MINUTE) + ",\"t\":{\"tier\":0,\"root\":\"btcl\",\"tenant\":\"btcl\",\"partnerId\":7,\"account\":9201,\"uom\":\"TF_min\",\"amount\":1,\"ref\":\"p1#L0\"}}");
        old.add("{\"k\":\"h\",\"id\":\"p1\",\"at\":" + (T0 + 9) + ",\"t\":{\"tier\":1,\"root\":\"btcl\",\"tenant\":\"res_1\",\"partnerId\":8,\"account\":9202,\"uom\":\"TF_min\",\"amount\":1,\"ref\":\"p1#L1\"}}");
        old.add("{\"k\":\"u\",\"id\":\"p1\",\"ref\":\"p1#L1\"}");
        Files.write(file, old, StandardCharsets.UTF_8);
        List<Leftover> wanted = TheReaderBefore.leftoversOf(file);

        FileSessionJournal j = new FileSessionJournal(file, 1024);
        assertThat(j.leftovers()).isEqualTo(wanted).hasSize(1);
        j.reserved("other", T0, RECORDS, held("other", 0, "1", "other#L0"));
        j.done("other");

        assertThat(lines(file)).as("a · the reserve still held · the newest reserve and its give-back").hasSize(4);
        assertThat(TheReaderBefore.leftoversOf(file)).as("the jar before reads the folded file the same").isEqualTo(wanted);
        assertThat(theNextStartReads(file)).isEqualTo(wanted);
        j.done("p1");
        assertThat(Files.size(file)).as("nothing open: emptied").isZero();
        j.close();
    }

    @Test
    void row4_theOpenLinesAlone_neverMakeEveryEndWriteTheFileAgain() throws Exception {
        Path file = dir.resolve("many.jsonl");
        FileSessionJournal j = new FileSessionJournal(file, 4 * 1024);
        for (int n = 0; n < 200; n++) j.reserved("live" + n, T0, RECORDS, held("live", 0, "1", "live" + n + "#L0"));
        int writtenAgain = 0;
        for (int k = 0; k < 400; k++) {
            j.reserved("end" + k, T0, RECORDS, held("end", 0, "1", "end" + k + "#L0"));
            long before = Files.size(file);
            j.done("end" + k);
            if (Files.size(file) < before) writtenAgain++;
            assertThat(Files.size(file)).as("never more than twice the open lines and one end").isLessThan(2 * 200 * 300 + 1000);
        }
        assertThat(writtenAgain).as("the file was written again at some ends, not at every one").isBetween(1, 10);
        assertThat(theNextStartReads(file)).hasSize(200);
        j.close();
    }

    @Test
    void row5_aReserveThatCameBack_stays_withTheOthers_andTheOrderOfTheReferencesIsKept() throws Exception {
        Path file = dir.resolve("refs.jsonl");
        FileSessionJournal j = new FileSessionJournal(file, 1);
        j.reserved("s", T0, RECORDS, held("s", 0, "1", "s#L0"));
        j.reserved("s", T0 + 1, RECORDS, held("s", 1, "2", "s#L1"));
        j.released("s", "s#L0");
        j.reserved("s", T0 + 2, RECORDS, held("s", 0, "3", "s#2#L0"));
        j.reserved("s", T0 + 3, RECORDS, held("s", 1, "4", "s#L1"));
        j.reserved("s", T0 + 4, RECORDS, held("s", 2, "5", "s#L2"));
        j.released("s", "s#L2");
        j.reserved("x", T0, RECORDS, held("x", 0, "1", "x#L0"));
        j.done("x");
        Leftover left = theNextStartReads(file).get(0);
        assertThat(left.reserves()).containsExactly(held("s", 1, "4", "s#L1"), held("s", 0, "3", "s#2#L0"));
        assertThat(left.lastAtMs()).as("the last moment the switch knew of it: the reserve that went back").isEqualTo(T0 + 4);
        assertThat(TheReaderBefore.leftoversOf(file)).containsExactly(left);
        j.close();
    }
}
