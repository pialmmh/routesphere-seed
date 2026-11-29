package com.telcobright.seed.switchledger;

import com.telcobright.rtc.domainmodel.LevelAdmission;
import com.telcobright.rtc.domainmodel.PartnerType;
import com.telcobright.rtc.domainmodel.nonentity.Tenant;
import com.telcobright.seed.prepaid.parity.LedgerCalls;
import com.telcobright.seed.sessionflow.api.ClosedSpan;
import com.telcobright.seed.sessionflow.api.IdentificationRule;
import com.telcobright.seed.sessionflow.dependencies.RoutesphereKit;
import com.telcobright.seed.sessionflow.dependencies.RoutesphereSettings;
import com.telcobright.seed.sessionflow.dependencies.SessionJournals;
import com.telcobright.seed.sessionflow.spi.TenantLookup;
import com.telcobright.seed.sessionflow.testkit.RecordingCdrSink;
import com.telcobright.seed.sessionflow.testkit.TenantTreeBuilder;
import com.telcobright.seed.switchledger.dependencies.SwitchLedgerSettings;
import com.telcobright.seed.switchledger.dependencies.SwitchLedgers;
import com.telcobright.seed.switchledger.samples.LedgerFlow;
import com.telcobright.statewalk.session.SessionTimings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * I324 · The two roads that close a tier AS IT IS HELD, on the REAL switch ledger: what its ROW holds is the charge and nothing moves —
 * whatever the session, or the journal of the sessions in the air, believes it holds ({@code seed-settle-from-the-open-row-i324.md} §6).
 *
 * <pre>
 *   a rotated span     the account is given up at a renewal it cannot fund: every window held was used, one whose answer was lost too
 *   a session left     handed over when its process died: the next start closes it and moves nothing, however many windows it held
 * </pre>
 *
 * The plants: the rotation settled at the session's own total → the first row red; the leftovers settled at the journal's sum → the other two.
 */
class HeldAsItStandsTest {

    private static final ZoneId DHAKA = ZoneId.of("Asia/Dhaka");
    private static final LocalDateTime LATER = LocalDateTime.of(2030, 1, 1, 0, 0);
    private static final Map<String, BigDecimal> LEAF_PAYS = Map.of("res_2#701", new BigDecimal("10"), "res_2#703", new BigDecimal("10"));
    private static final Map<String, Integer> PARTNERS = Map.of("AA:01", 701, "AA:03", 703);

    @TempDir Path dir;

    /** Unilever (701): account 11 with two windows, account 12 the next purchase · Handed (703): account 31. */
    private final LedgerLab lab = LedgerLab.open().schema("btcl").schema("res_2")
        .account("res_2", 11, 1, "OTH_ea", "20").account("res_2", 12, 2, "OTH_ea", "100").account("res_2", 31, 3, "OTH_ea", "100");
    private final Tenant root = new TenantTreeBuilder()
        .root("btcl").partner(2, "res_2", PartnerType.RESELLER).and()
        .tenant("res_2", "btcl")
            .partner(701, "Unilever", PartnerType.CUSTOMER).account(701, 11, 1, "OTH_ea", "20", LATER).account(701, 12, 2, "OTH_ea", "100", LATER)
            .partner(703, "Handed", PartnerType.CUSTOMER).account(703, 31, 3, "OTH_ea", "100", LATER)
            .and()
        .build();
    private final LedgerCalls calls = new LedgerCalls();

    @AfterEach
    void closeTheLab() { lab.close(); }

    @Test
    void aRotatedSpan_paysEveryWindowItsAccountPaid_theOneWhoseAnswerWasLostToo() {
        lab.start();
        LedgerFlow flow = new LedgerFlow(kitOn("in-the-air-1"), PARTNERS, LEAF_PAYS) {
            @Override protected Long nextAccount(Session session, LevelAdmission level) { return Long.valueOf(11).equals(level.getPackageAccountId()) ? 12L : null; }
        };
        LedgerFlow.Session session = LedgerFlow.session("r-1", "AA:01");
        assertThat(flow.admit(session, true).accepted()).isTrue();                           // the first window: 10 left on account 11
        calls.loseTheAnswerOfTheNextWrite();
        assertThat(flow.renewReserves(session)).as("a fault never cuts a session: the whole period").isEqualTo(60.0);
        assertThat(calls.answersLost()).as("the ledger took the second window").isEqualTo(1);
        assertThat(lab.cachedBalance("res_2", 11)).isEqualByComparingTo("0");
        assertThat(session.levels.get(0).getTotalReserved()).as("the session recorded nothing of it").isEqualByComparingTo("10");

        assertThat(flow.renewReserves(session)).as("account 11 is spent: account 12 takes over").isEqualTo(60.0);

        assertThat(session.closedSpans).hasSize(1);
        ClosedSpan span = session.closedSpans.get(0);
        assertThat(span.settlement().charged()).as("both windows were used and paid").isEqualByComparingTo("20");
        assertThat(span.settlement().returned()).isEqualByComparingTo("0");
        assertThat(lab.cachedBalance("res_2", 11)).as("20 paid in, 20 used: at the session's own total one used window would come back").isEqualByComparingTo("0");
        assertThat(lab.cachedRow("res_2", "r-1#L0")).as("the first series' row is gone").isNull();
        assertThat(lab.cachedRow("res_2", "r-1.2#L0").getReserveUnit()).as("the second series' first window").isEqualByComparingTo("10");
        assertThat(lab.cachedBalance("res_2", 12)).isEqualByComparingTo("90");
    }

    @Test
    void aSessionLeftHandedOver_withThreeWindows_isClosedAsItIsHeld_nothingComesBack() {
        assertThat(theBalanceAfterTheNextStart("h-3", 2)).as("100 paid in, three windows held when the process died: 70").isEqualByComparingTo("70");
    }

    @Test
    void aSessionLeftHandedOver_withOneWindow_isClosedAsItIsHeld_nothingComesBack() {
        assertThat(theBalanceAfterTheNextStart("h-1", 0)).as("100 paid in, one window held when the process died: 90").isEqualByComparingTo("90");
    }

    /** A session of one window and {@code renewals} more, handed over; its process dies; the next start closes it. The account's balance then. */
    private BigDecimal theBalanceAfterTheNextStart(String id, int renewals) {
        lab.start();
        LedgerFlow before = new LedgerFlow(kitOn(id), PARTNERS, LEAF_PAYS);
        LedgerFlow.Session session = LedgerFlow.session(id, "AA:03");
        assertThat(before.admit(session, true).accepted()).isTrue();
        assertThat(before.handOver(session, () -> true)).isTrue();
        for (int w = 0; w < renewals; w++) assertThat(before.renewReserves(session)).isEqualTo(60.0);
        assertThat(lab.cachedRow("res_2", id + "#L0").getReserveUnit()).isEqualByComparingTo(BigDecimal.valueOf(10L * (renewals + 1)));

        LedgerFlow after = new LedgerFlow(kitOn(id), PARTNERS, LEAF_PAYS);                          // the next start: a new port, the same journal
        after.publishWhatWasLeftInTheAir();

        assertThat(lab.cachedReserveRows("res_2")).as("the row is closed: the reaper can never give it back").isZero();
        return lab.cachedBalance("res_2", 31);
    }

    /** A kit on the lab's ledger (a port of its own: its memory of answers starts empty, as a start's does), its journal of the sessions in the air in a file. */
    private RoutesphereKit kitOn(String journal) {
        return RoutesphereKit.builder()
            .tenants(TenantLookup.of(root))
            .identification(List.of(new IdentificationRule("vlan", "gw-1:310", "btcl")))
            .ledger(SwitchLedgers.memLedger(calls.counting(lab.ledger()), SwitchLedgerSettings.standard(), Clock.system(DHAKA)))
            .cdr(new RecordingCdrSink())
            .journal(SessionJournals.file(dir.resolve(journal + ".log")))
            .zone(DHAKA)
            .clock(Clock.system(DHAKA))
            .settings(new RoutesphereSettings(4, 2, 60, new SessionTimings(2, 2, 2, 20), 60, 0, 0, false, 200))
            .build();
    }
}
