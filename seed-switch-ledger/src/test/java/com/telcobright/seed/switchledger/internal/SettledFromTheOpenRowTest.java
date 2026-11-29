package com.telcobright.seed.switchledger.internal;

import com.telcobright.memledger.api.MemLedger;
import com.telcobright.rtc.domainmodel.LevelAdmission;
import com.telcobright.rtc.domainmodel.mysqlentity.PackageAccount;
import com.telcobright.rtc.domainmodel.mysqlentity.Partner;
import com.telcobright.rtc.domainmodel.nonentity.Tenant;
import com.telcobright.seed.sessionflow.api.TierSettlement;
import com.telcobright.seed.sessionflow.spi.LedgerPort;
import com.telcobright.seed.sessionflow.spi.LedgerPort.LedgerFault;
import com.telcobright.seed.sessionflow.spi.LedgerPort.Reservation;
import com.telcobright.seed.switchledger.LedgerLab;
import com.telcobright.seed.switchledger.dependencies.SwitchLedgerSettings;
import com.telcobright.seed.switchledger.dependencies.SwitchLedgers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * I324 · A held tier is settled from its OPEN ROW, on the REAL MemLedger. At every hold the row and the account move in ONE record, so the
 * row says what the account paid under the tier's reference — whatever the session believes it holds. The rows (the design's numbers,
 * {@code seed-settle-from-the-open-row-i324.md} §3; row 2 is the session's, {@code ARenewalAnsweredUnknownIsSettledByTheRowTest}):
 *
 * <pre>
 *   row 1  a renewal the ledger TOOK while its answer was lost (the session heard a fault and recorded nothing): its window comes back
 *   row 3  the same window asked again at the next tick (the session's count did not move): held twice, the extra one comes back
 *   row 4  a hold the session believes in and the ledger never took (lost with its record): only what the row holds is counted
 *   row 5  the row and the tier agree: the record's digits are the tier's own, whatever scale the row carries; nothing is said
 *   row 6  a disagreement is ONE line after the record: the reference, the account, its schema, the difference
 * </pre>
 *
 * The plant: "the tier's total settles" ({@code SwitchUnit.heldByTheRow} answers the tier's own total) → rows 1, 3, 4 and 6 red. A second
 * plant for row 5 alone: "always the row's own number" (no equal-by-value step) → row 5 red where the cache keeps a number's scale.
 */
class SettledFromTheOpenRowTest {

    private static final BigDecimal ONE = BigDecimal.ONE;

    private final LedgerLab lab = LedgerLab.open().schema("res_2").account("res_2", 11, 1, "TF_min", "100").account("res_2", 12, 2, "TF_min", "100");
    private final AtomicBoolean theNextAnswerIsLost = new AtomicBoolean();
    private LedgerPort port;

    @BeforeEach
    void start() {
        lab.start();
        port = SwitchLedgers.over(aLedgerWhoseAnswerMayBeLost(lab.ledger()), SwitchLedgerSettings.standard(), Clock.systemUTC()).port();
    }

    @AfterEach
    void stop() { lab.close(); }

    @Test
    void row1_aRenewalTheLedgerTookWhileItsAnswerWasLost_comesBackAtTheSettlement() {
        LevelAdmission level = tier(11L);
        hold(level, "s-1#L0");                                                               // the admission's window
        hold(level, "s-1#L0#W2");                                                            // a renewal, answered
        aHoldTakenAndItsAnswerLost(level, "s-1#L0#W3");                                      // a renewal the session hears as a fault

        assertThat(lab.cachedRow("res_2", "s-1#L0").getReserveUnit()).as("the ledger took the third window").isEqualByComparingTo("3");
        assertThat(TierSettlement.reservedOf(level)).as("the session believes it holds two").isEqualByComparingTo("2");
        assertThat(lab.cachedBalance("res_2", 11)).isEqualByComparingTo("97");

        TierSettlement settled = port.settle(level, new BigDecimal("2"));                    // two minutes used, two charged

        assertThat(lab.cachedBalance("res_2", 11)).as("100 paid in, 2 used: 98 — the window of the lost answer is back").isEqualByComparingTo("98");
        assertThat(settled.reserved()).as("what the row held").isEqualByComparingTo("3");
        assertThat(settled.charged()).isEqualByComparingTo("2");
        assertThat(settled.returned()).isEqualByComparingTo("1");
        assertThat(settled.balanceAfter()).isEqualByComparingTo("98");
        assertThat(settled.closed()).isTrue();
        assertThat(lab.cachedReserveRows("res_2")).as("the row died with the settlement").isZero();
    }

    @Test
    void row3_theSameWindowAskedAgainAtTheNextTick_isHeldTwice_andTheExtraOneComesBack() {
        LevelAdmission level = tier(11L);
        hold(level, "s-3#L0");
        aHoldTakenAndItsAnswerLost(level, "s-3#L0#W2");                                      // taken; the session's count did not move
        hold(level, "s-3#L0#W2");                                                            // the next tick asks the SAME window: taken again

        assertThat(lab.cachedRow("res_2", "s-3#L0").getReserveUnit()).as("one window, held twice").isEqualByComparingTo("3");
        assertThat(TierSettlement.reservedOf(level)).isEqualByComparingTo("2");

        TierSettlement settled = port.settle(level, new BigDecimal("2"));

        assertThat(lab.cachedBalance("res_2", 11)).as("100 paid in, 2 used: 98").isEqualByComparingTo("98");
        assertThat(settled.returned()).isEqualByComparingTo("1");
    }

    @Test
    void row4_aHoldTheLedgerNeverTook_isNotCounted_onlyWhatTheRowHolds() {
        LevelAdmission level = tier(11L);
        hold(level, "s-4#L0");
        hold(level, "s-4#L0#W2");
        level.addToTotalReserved(ONE);                                                       // a third the session believes in; the ledger holds no
        level.incrementReservationCount();                                                   // record of it (lost with its WAL): the account never paid it
        assertThat(lab.cachedRow("res_2", "s-4#L0").getReserveUnit()).isEqualByComparingTo("2");
        assertThat(lab.cachedBalance("res_2", 11)).isEqualByComparingTo("98");

        TierSettlement settled = port.settle(level, new BigDecimal("2.5"));                  // 2.5 used

        assertThat(lab.cachedBalance("res_2", 11)).as("100 paid in, 2.5 used: 97.5 — the tier's total (3) would have given 0.5 that was never taken")
            .isEqualByComparingTo("97.5");
        assertThat(settled.reserved()).isEqualByComparingTo("2");
        assertThat(settled.returned()).as("the session outran what the row held").isEqualByComparingTo("-0.5");
    }

    @Test
    void row5_theRowAndTheTierAgree_theRecordsDigitsAreTheTiersOwn_andNothingIsSaid() {
        LevelAdmission plain = tier(12L), scaled = tier(11L);
        hold(plain, "s-5a#L0");                                                              // the control: the row holds 1, the tier 1
        port.reserve(scaled, new BigDecimal("1.00"), "s-5b#L0").orElseThrow();               // the row holds 1.00 …
        scaled.setDebitReference("s-5b#L0");
        scaled.setReservedAmount(ONE);                                                       // … and the tier's own total is 1: equal, another scale
        scaled.incrementReservationCount();

        String said = whatIsSaidWhile(() -> {
            TierSettlement control = port.settle(plain, new BigDecimal("0.5")), settled = port.settle(scaled, new BigDecimal("0.5"));
            assertThat(settled.reserved()).as("the tier's own number, not the row's 1.00").isSameAs(scaled.getTotalReserved());
            assertThat(settled.returned().toPlainString()).as("the digits the tier's total always gave").isEqualTo(control.returned().toPlainString()).isEqualTo("0.5");
        });

        assertThat(lastAmountOf(11)).as("the account's row: the same digits as the control's").isEqualTo(lastAmountOf(12));
        assertThat(lab.cachedBalance("res_2", 11)).isEqualByComparingTo("99.5");
        assertThat(said).as("the row and the tier agree: no line").doesNotContain("the row settles");
    }

    @Test
    void row6_aDisagreementIsOneLineAfterTheRecord_theReferenceTheAccountItsSchemaTheDifference() {
        LevelAdmission level = tier(11L);
        hold(level, "s-6#L0");
        aHoldTakenAndItsAnswerLost(level, "s-6#L0#W2");

        String said = whatIsSaidWhile(() -> {
            port.settle(level, ONE);
            port.settle(level, ONE);                                                         // asked again: the first answer, no second line
        });

        List<String> lines = said.lines().filter(line -> line.contains("the row settles")).toList();
        assertThat(lines).as("ONE line for the session").hasSize(1);
        assertThat(lines.get(0)).contains("s-6#L0").contains("the reserve row holds 2 but the tier reserved 1").contains("account 11 of res_2").contains("1 more");
    }

    // ── the lab ─────────────────────────────────────────────────────────────

    /** A hold the ledger answers, recorded on the level as the base records it ({@code TierReserve.recordReserve}). */
    private void hold(LevelAdmission level, String reference) {
        Reservation held = port.reserve(level, ONE, reference).orElseThrow();
        if (level.getDebitReference() == null) { level.setDebitReference(reference); level.setReservedAmount(held.reserved()); }
        else level.addToTotalReserved(held.reserved());
        level.setBalanceAfter(held.balanceAfter());
        level.incrementReservationCount();
    }

    /** The unknown outcome that was APPLIED: the ledger writes the hold's record and its answer never comes — the session records nothing. */
    private void aHoldTakenAndItsAnswerLost(LevelAdmission level, String reference) {
        theNextAnswerIsLost.set(true);
        assertThatThrownBy(() -> port.reserve(level, ONE, reference)).as("the session hears a fault, never a refusal").isInstanceOf(LedgerFault.class);
        assertThat(theNextAnswerIsLost).as("the write reached the ledger").isFalse();
    }

    /** The lab's ledger; when told so, ONE write is applied and then answered by an exception (no answer in time). */
    private MemLedger aLedgerWhoseAnswerMayBeLost(MemLedger real) {
        return (MemLedger) Proxy.newProxyInstance(MemLedger.class.getClassLoader(), new Class<?>[] {MemLedger.class}, (proxy, method, args) -> {
            try {
                Object answer = method.invoke(real, args);
                if (method.getName().equals("execCrud") && theNextAnswerIsLost.compareAndSet(true, false)) {
                    throw new IllegalStateException("no answer in time (the lab: the write was APPLIED, its answer lost)");
                }
                return answer;
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }

    /** The account row's last move as the cache holds it, digit for digit. */
    private String lastAmountOf(long accountId) {
        PackageAccount cached = lab.ledger().getEntity("res_2", Books.ACCOUNT, accountId);
        return cached.getLastAmount().toPlainString();
    }

    /** What the log says while {@code work} runs (slf4j-simple writes to System.err as it is at the write). */
    private static String whatIsSaidWhile(Runnable work) {
        PrintStream before = System.err;
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        System.setErr(new PrintStream(bytes, true, StandardCharsets.UTF_8));
        try {
            work.run();
        } finally {
            System.setErr(before);
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    private static LevelAdmission tier(Long accountId) {
        Partner partner = new Partner();
        partner.setIdPartner(701);
        PackageAccount account = new PackageAccount();
        account.setId(accountId);
        account.setUom("TF_min");
        LevelAdmission level = new LevelAdmission(0, new Tenant("res_2"), partner, account);
        level.setRate(ONE);
        level.setReservedAmount(BigDecimal.ZERO);
        return level;
    }
}
