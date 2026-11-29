package com.telcobright.seed.prepaid.parity;

import com.telcobright.rtc.domainmodel.LevelAdmission;
import com.telcobright.rtc.domainmodel.mysqlentity.PackageAccount;
import com.telcobright.seed.prepaid.api.PayingTier;
import com.telcobright.seed.sessionflow.api.RoutesphereFlow;
import com.telcobright.seed.sessionflow.api.SessionCause;
import com.telcobright.seed.sessionflow.dependencies.RoutesphereKit;
import com.telcobright.seed.sessionflow.spi.LedgerPort;
import com.telcobright.seed.switchledger.api.LedgerAccount;
import com.telcobright.seed.switchledger.api.LedgerPurchase;
import com.telcobright.seed.switchledger.internal.Books;
import com.telcobright.seed.switchledger.internal.UnitOfWork;
import com.telcobright.statewalk.session.Verdict;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

import static com.telcobright.seed.prepaid.parity.ParityScene.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * I310 (A-0280, N for S6) · a lane that NAMES its accounts by id is read by those ids alone: its taps' ledger calls do not grow with the
 * payer's history, no whole table is read on its admission, and a row in doubt elsewhere refuses it nothing. Unilever's (701) accounts on
 * res_2 — 11 {@code TF_min} 2.5 (purchase 1, the sooner), 13 {@code TF_min} 100 (purchase 3), 12 cash — over the REAL switch ledger on H2 and
 * its three roads ({@link LedgerRoad}); the MemLedger's calls are counted ({@link LedgerCalls}). Only the subscriber's tier charges, as the
 * WiFi's. The rows' names are A-0280's (w1 … w10, w15, w16) and routesphere's (w11 … w14; w14 in seed-switch-ledger).
 */
class NamedAccountsTest {

    private static final Map<Long, String> J4 = Map.of(1L, "2027-06-01 00:00:00", 3L, "2030-01-01 00:00:00");
    private static final String RES_2 = "res_2";

    /** What each call's lane names, by the call's id. */
    private final Map<String, List<Long>> names = new ConcurrentHashMap<>();
    private final AtomicReference<PayingTier> tierAsked = new AtomicReference<>();
    private ParityScene scene;

    @AfterEach
    void close() { if (scene != null) scene.close(); }

    // ── w1, the judge: the payer's history costs nothing ────────────────────

    @Test
    void w1_aPayerWith5000SpentAccounts_andOneNamed_costsTheCallsOfAPayerWithOne() {
        int withAHistory = callsOfATap(LedgerRoad.BARE, 5_000), withNone = callsOfATap(LedgerRoad.BARE, 0);
        System.out.println("w1: ledger calls of one tap — a payer with 5 000 spent accounts + 1 named: " + withAHistory + "; a payer with 1: " + withNone);
        assertThat(withAHistory).as("the same calls, whatever the payer ever bought").isEqualTo(withNone);
    }

    @ParameterizedTest
    @EnumSource(LedgerRoad.class)
    void w1_onEveryRoad_w10_theWrappersPassTheVerbOn(LedgerRoad road) {
        assertThat(callsOfATap(road, 200)).isEqualTo(callsOfATap(road, 0));
    }

    /** The ledger's calls of one tap naming account 13, of a payer with {@code spent} spent purchases beside it — no table is read. */
    private int callsOfATap(LedgerRoad road, int spent) {
        try (ParityScene one = open(road)) {
            spentPurchasesOfUnilever(one, spent);
            one.calls.reset();
            names.put("i310-w1", List.of(13L));
            one.admitted("i310-w1", UNILEVER, DOMESTIC);
            assertThat(one.balance(RES_2, 13)).isEqualByComparingTo("99");
            assertThat(one.calls.lists()).as("no whole table").isZero();
            return one.calls.all();
        }
    }

    // ── w2: no whole-table index on an admission's thread ───────────────────

    @ParameterizedTest
    @EnumSource(value = LedgerRoad.class, names = {"GATED", "BARE_GHOST_FREE"})
    void w2_noTableIsRead_atTheTiersFirstTap_norAfterAMerge(LedgerRoad road) {
        scene = open(road);

        tap("i310-first", 13L);
        assertThat(scene.calls.lists()).as("the tier's first tap").isZero();
        refused("i310-unknown", 999L);
        assertThat(scene.recorder.merges).as("precondition: a merge ran (it forgets every index)").hasValue(1);
        scene.calls.reset();
        tap("i310-after", 13L);

        assertThat(scene.calls.lists()).as("after a merge").isZero();
        assertThat(scene.balance(RES_2, 13)).isEqualByComparingTo("98");
    }

    // ── w3: a row in doubt elsewhere refuses nothing ────────────────────────

    @ParameterizedTest
    @EnumSource(LedgerRoad.class)
    void w3_rowsInDoubtElsewhereInTheTables_refuseTheTapNothing(LedgerRoad road) {
        scene = open(road);
        scene.calls.putInDoubt(Books.ACCOUNT, 11);                                  // another account of the payer
        scene.calls.putInDoubt(Books.ACCOUNT, 51);                                  // an ad account
        scene.calls.putInDoubt(Books.PURCHASE, 11);                                 // and an ad purchase

        tap("i310-doubt", 13L);

        assertThat(scene.balance(RES_2, 13)).isEqualByComparingTo("99");
    }

    @Test
    void w3_theNamedRowItselfInDoubt_isNeverNoBalance() {
        scene = open(LedgerRoad.BARE);
        scene.calls.putInDoubt(Books.ACCOUNT, 13);

        Verdict verdict = admit("i310-own-doubt", 13L);

        assertThat(verdict.accepted()).isFalse();
        assertThat(verdict.cause()).as("the ledger could not say: never a balance case").isNotEqualTo(SessionCause.INSUFFICIENT_BALANCE);
        assertThat(scene.rows(RES_2)).isZero();
    }

    // ── w4: an id the ledger does not hold (I266 stays) ─────────────────────

    @ParameterizedTest
    @EnumSource(value = LedgerRoad.class, names = {"GATED", "BARE_GHOST_FREE"})
    void w4_aPurchaseWrittenBehindTheCache_costsOneMerge_andPays(LedgerRoad road) {
        scene = open(road);
        tap("i310-w4-first", 13L);
        scene.lab.purchase(RES_2, 16, UNILEVER, "2030-01-01 00:00:00");
        scene.lab.account(RES_2, 56, 16, "TF_min", "100");

        tap("i310-w4-new", 56L);

        assertThat(scene.balance(RES_2, 56)).isEqualByComparingTo("99");
        assertThat(scene.recorder.merges).as("ONE merge").hasValue(1);
    }

    @ParameterizedTest
    @EnumSource(LedgerRoad.class)
    void w4_aSaleThroughTheSharedLedger_needsNoMerge_andNoTable(LedgerRoad road) {
        scene = open(road);
        tap("i310-w4-first", 13L);
        sellThroughTheLedger(scene, 16, UNILEVER, 56, "TF_min", "ACTIVE", LATER);
        scene.calls.reset();

        tap("i310-w4-through", 56L);

        assertThat(scene.balance(RES_2, 56)).isEqualByComparingTo("99");
        assertThat(scene.recorder.merges).hasValue(0);
        assertThat(scene.calls.lists()).isZero();
    }

    @ParameterizedTest
    @EnumSource(value = LedgerRoad.class, names = {"GATED", "BARE_GHOST_FREE"})
    void w4_anIdNotHeldEvenThen_isTheNoBalanceCause_rememberedForAMinute(LedgerRoad road) {
        scene = open(road);

        for (int tap = 1; tap <= 5; tap++) {
            refused("i310-w4-none-" + tap, 999L);
            scene.talk(5);
        }
        assertThat(scene.recorder.merges).as("ONE merge for five taps").hasValue(1);
        scene.talk(40);                                                             // 65 s after the merge
        refused("i310-w4-none-6", 999L);
        assertThat(scene.recorder.merges).as("remembered for 60 s, not longer").hasValue(2);
    }

    @ParameterizedTest
    @EnumSource(value = LedgerRoad.class, names = {"GATED", "BARE_GHOST_FREE"})
    void w4_aMergeThatCannotReadTheStore_isTheStoresFailure_neverNoBalance(LedgerRoad road) {
        scene = open(road);
        scene.lab.execute("ALTER TABLE res_2.packagepurchase RENAME TO packagepurchase_gone");

        assertThat(admit("i310-w4-store", 999L).cause()).isEqualTo(SessionCause.BILLING_SYSTEM_ERROR);
    }

    // ── w5, w11: what a named account must be ───────────────────────────────

    @ParameterizedTest
    @EnumSource(LedgerRoad.class)
    void w5_anotherPartnersAccount_isDropped(LedgerRoad road) {
        scene = open(road);

        refused("i310-w5-other", 41L);                                              // PackagesOnly's

        assertThat(scene.balance(RES_2, 41)).isEqualByComparingTo("100");
        assertThat(scene.recorder.merges).as("it is held: no merge").hasValue(0);
    }

    @ParameterizedTest
    @EnumSource(LedgerRoad.class)
    void w5_w11_aPurchaseOfItsOwnThatIsNotActive_isDropped_andNoIndexIsMade(LedgerRoad road) {
        scene = open(road);
        sellThroughTheLedger(scene, 17, UNILEVER, 57, "TF_min", "SUSPENDED", LATER);
        scene.calls.reset();

        refused("i310-w5-suspended", 57L);

        assertThat(scene.balance(RES_2, 57)).isEqualByComparingTo("100");
        assertThat(scene.calls.lists()).as("held for this partner, and no index is made to find it").isZero();
        assertThat(scene.recorder.merges).hasValue(0);
    }

    @ParameterizedTest
    @EnumSource(LedgerRoad.class)
    void w5_anExpiredPurchase_isDropped(LedgerRoad road) {
        scene = openOnTheLedgersPurchases(Map.of(), Map.of(), road, this::namingLane);   // purchase 3 (account 13) EXPIRED

        refused("i310-w5-expired", 13L);

        assertThat(scene.balance(RES_2, 13)).isEqualByComparingTo("100");
    }

    @ParameterizedTest
    @EnumSource(LedgerRoad.class)
    void w5_aUnitOutsideTheLanes_isDropped(LedgerRoad road) {
        scene = open(road);
        sellThroughTheLedger(scene, 18, UNILEVER, 58, "AD_view", "ACTIVE", LATER);

        refused("i310-w5-unit", 58L);

        assertThat(scene.balance(RES_2, 58)).isEqualByComparingTo("100");
    }

    @Test
    void namingNone_andANullAnswer_areTheNoBalanceCause_withNoLedgerCall() {
        scene = open(LedgerRoad.BARE);
        scene.calls.reset();

        refused("i310-empty");
        names.remove("i310-null");                                                  // the lane answers null for it
        assertThat(scene.admit(scene.call("i310-null", UNILEVER, DOMESTIC)).cause()).isEqualTo(SessionCause.INSUFFICIENT_BALANCE);

        assertThat(scene.calls.all()).as("none pays — and nothing is asked").isZero();
        assertThat(scene.rows(RES_2)).isZero();
    }

    // ── w6: K first taps at once ────────────────────────────────────────────

    @ParameterizedTest
    @EnumSource(LedgerRoad.class)
    void w6_manyFirstTapsAtOnceOnOnePayer_eachIsAdmittedOnItsOwnAccount(LedgerRoad road) throws Exception {
        scene = open(road);
        int taps = 16;
        for (int i = 0; i < taps; i++) sellThroughTheLedger(scene, 100 + i, UNILEVER, 200 + i, "TF_min", "ACTIVE", LATER);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(taps);
        try {
            List<Future<Verdict>> verdicts = new ArrayList<>();
            for (int i = 0; i < taps; i++) {
                String id = "i310-w6-" + i;
                long account = 200 + i;
                verdicts.add(pool.submit(() -> { go.await(); return admit(id, account); }));
            }
            go.countDown();
            for (Future<Verdict> verdict : verdicts) assertThat(verdict.get().accepted()).as(String.valueOf(verdict.get().cause())).isTrue();
        } finally {
            pool.shutdownNow();
        }
        for (int i = 0; i < taps; i++) assertThat(scene.balance(RES_2, 200 + i)).as("account " + (200 + i)).isEqualByComparingTo("99");
    }

    // ── w7: the lane's order ────────────────────────────────────────────────

    @Test
    void w7_twoNamedIds_theLanesOrderDecides_theSecondPaysOnlyWhenTheFirstCannot() {
        scene = open(LedgerRoad.BARE);
        sellThroughTheLedger(scene, 19, UNILEVER, 59, "TF_min", "ACTIVE", LATER, "0");

        tap("i310-w7-a", 13L, 11L);                                                 // the catalog's soonest is 11: the lane's order wins
        assertThat(scene.balance(RES_2, 13)).isEqualByComparingTo("99");
        assertThat(scene.balance(RES_2, 11)).isEqualByComparingTo("2.5");

        tap("i310-w7-b", 59L, 11L);                                                 // the first is empty
        assertThat(scene.balance(RES_2, 59)).isEqualByComparingTo("0");
        assertThat(scene.balance(RES_2, 11)).isEqualByComparingTo("1.5");

        tap("i310-w7-c", 41L, 13L, 13L);                                            // a foreign id is dropped, a repeated one is one
        assertThat(scene.balance(RES_2, 13)).isEqualByComparingTo("98");
        assertThat(scene.balance(RES_2, 41)).isEqualByComparingTo("100");
    }

    @Test
    void theSameAnswerTwice_theListRoadAndTheNamedRoad_holdTheSame() {
        scene = open(LedgerRoad.BARE);
        tap("i310-same", 13L);
        BigDecimal named = scene.balance(RES_2, 13);
        scene.close();
        scene = openOnTheLedgersPurchases(Map.of(), J4, LedgerRoad.BARE, kit -> CallLane.onPrepaid(kit, rates(), Map.of(DOMESTIC, PORTED),
            CallPrepaid.of(kit, rates(), (call, tier, fundable) -> fundable.stream().filter(a -> a.getId() == 13).toList(), (call, tier) -> tier.levelIndex() == 0)));
        scene.admitted("i310-list", UNILEVER, DOMESTIC);

        assertThat(scene.balance(RES_2, 13)).isEqualByComparingTo(named);
    }

    // ── w8: renewals and dry runs ───────────────────────────────────────────

    @Test
    void w8_aRenewal_andADryRun_readNoTable() {
        scene = open(LedgerRoad.BARE);
        CallContext call = tap("i310-w8", 13L);
        scene.answer(call);
        scene.calls.reset();

        assertThat(scene.renew(call)).isEqualTo(60.0);
        assertThat(scene.balance(RES_2, 13)).as("the account held at admission").isEqualByComparingTo("98");
        assertThat(scene.calls.lists()).isZero();

        scene.calls.reset();
        names.put("i310-dry", List.of(13L));
        CallContext dry = scene.call("i310-dry", UNILEVER, DOMESTIC);
        dry.dryRun = true;
        assertThat(scene.admit(dry).accepted()).isTrue();
        assertThat(scene.calls.lists()).isZero();
        assertThat(scene.balance(RES_2, 13)).as("a dry run holds nothing").isEqualByComparingTo("98");
    }

    // ── w12: the merge's question makes no index ────────────────────────────

    @ParameterizedTest
    @EnumSource(LedgerRoad.class)
    void w12_askingForAHeldAccountOfThisPartner_withNoIndexKept_makesNone(LedgerRoad road) {
        scene = open(road);
        tap("i310-w12", 13L);                                                       // the tier as the walk asks it
        scene.calls.reset();
        PayingTier tier = tierAsked.get();

        LedgerPort.NewRows known = scene.recorder.mergeIfUnknown(new LevelAdmission(tier.levelIndex(), tier.tenant(), tier.partner(), null), 13L);

        assertThat(known).isEqualTo(LedgerPort.NewRows.KNOWN);
        assertThat(scene.calls.lists()).as("none kept: nothing to join, and none is made").isZero();
    }

    @Test
    void w12_anAccountAskedForByTheMerge_stillJoinsAnIndexThatIsKept() {
        scene = open(LedgerRoad.BARE);
        tap("i310-w12-join", 13L);
        PayingTier tier = tierAsked.get();
        LevelAdmission buyer = new LevelAdmission(tier.levelIndex(), tier.tenant(), tier.partner(), null);
        assertThat(ids(scene.recorder.accountsOf(buyer).orElseThrow())).as("precondition: the list is made, its index kept").doesNotContain(56L);
        sellThroughTheLedger(scene, 16, UNILEVER, 56, "TF_min", "ACTIVE", LATER);
        scene.calls.reset();

        scene.recorder.mergeIfUnknown(buyer, 56L);

        assertThat(ids(scene.recorder.accountsOf(buyer).orElseThrow())).contains(56L);
        assertThat(scene.calls.lists()).as("it joined the kept index: no table read again").isZero();
    }

    // ── w13: the parts that cannot stand together ───────────────────────────

    @Test
    void w13_namedAccountsWithPayableAccounts_orWithProductKeys_isRefusedAtBuild_inWords() {
        scene = open(LedgerRoad.BARE);

        assertThatThrownBy(() -> CallPrepaid.builder(scene.kit, rates()).namedAccounts((call, tier) -> List.of()).payableAccounts((call, tier, list) -> list).build(scene.kit))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("namedAccounts AND payableAccounts");
        assertThatThrownBy(() -> CallPrepaid.builder(scene.kit, rates()).namedAccounts((call, tier) -> List.of()).productKeys(call -> List.of("880")).build(scene.kit))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("namedAccounts AND productKeys");
    }

    // ── w15: remembered as unknown stops the merge only ─────────────────────

    @ParameterizedTest
    @EnumSource(value = LedgerRoad.class, names = {"GATED", "BARE_GHOST_FREE"})
    void w15_anIdRememberedAsUnknown_thatTheLedgerHoldsAtTheNextTap_pays(LedgerRoad road) {
        scene = open(road);
        refused("i310-w15-none", 56L);
        assertThat(scene.recorder.merges).as("precondition: looked for once, remembered for 60 s").hasValue(1);
        sellThroughTheLedger(scene, 16, UNILEVER, 56, "TF_min", "ACTIVE", LATER);
        scene.talk(5);                                                              // well inside the 60 s

        tap("i310-w15-held", 56L);

        assertThat(scene.balance(RES_2, 56)).isEqualByComparingTo("99");
        assertThat(scene.recorder.merges).as("the memory stops the merge only, never the read").hasValue(1);
    }

    // ── w16: the purchase's partner is compared at every read ───────────────

    @ParameterizedTest
    @EnumSource(LedgerRoad.class)
    void w16_aPurchaseMovedToAnotherPartner_stopsPayingAtOnce_andPaysAgainWhenMovedBack(LedgerRoad road) {
        scene = open(road);
        tap("i310-w16-its-own", 13L);
        assertThat(scene.balance(RES_2, 13)).as("precondition: it pays its own partner").isEqualByComparingTo("99");

        moveThePurchase(scene, 3, PACKAGES_ONLY);
        refused("i310-w16-moved", 13L);
        assertThat(scene.balance(RES_2, 13)).as("another partner's from the next tap on").isEqualByComparingTo("99");

        moveThePurchase(scene, 3, UNILEVER);
        tap("i310-w16-back", 13L);
        assertThat(scene.balance(RES_2, 13)).isEqualByComparingTo("98");
        assertThat(scene.recorder.merges).as("held all the time: no merge").hasValue(0);
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private ParityScene open(LedgerRoad road) { return openOnTheLedgersPurchases(Map.of(), J4, road, this::namingLane); }

    /** The call's lane on its Prepaid, naming what the test put for the call; only the subscriber's tier charges. */
    private RoutesphereFlow<CallContext> namingLane(RoutesphereKit kit) {
        return CallLane.onPrepaid(kit, rates(), Map.of(DOMESTIC, PORTED), CallPrepaid.named(kit, rates(), (call, tier) -> {
            tierAsked.set(tier);
            return names.get(call.sessionId());
        }));
    }

    private CallContext tap(String id, Long... accounts) {
        names.put(id, List.of(accounts));
        return scene.admitted(id, UNILEVER, DOMESTIC);
    }

    private Verdict admit(String id, Long... accounts) {
        names.put(id, List.of(accounts));
        return scene.admit(scene.call(id, UNILEVER, DOMESTIC));
    }

    private void refused(String id, Long... accounts) {
        assertThat(admit(id, accounts).cause()).as(id).isEqualTo(SessionCause.INSUFFICIENT_BALANCE);
    }

    private static List<Long> ids(List<PackageAccount> accounts) { return accounts.stream().map(PackageAccount::getId).toList(); }

    private static void spentPurchasesOfUnilever(ParityScene scene, int count) {
        for (int from = 0; from < count; from += 250) {
            UnitOfWork unit = new UnitOfWork(scene.lab.ledger());
            for (int i = from; i < Math.min(count, from + 250); i++) stage(unit, 10_000 + i, UNILEVER, 20_000 + i, "TF_min", "ACTIVE", LATER, "0");
            unit.commit("spent purchases " + from);
        }
    }

    /** A sale THROUGH the shared ledger: the purchase and its account land in the cache itself; no index of this port is told. */
    private static void sellThroughTheLedger(ParityScene scene, long purchase, int partner, long account, String uom, String status, LocalDateTime expires) {
        sellThroughTheLedger(scene, purchase, partner, account, uom, status, expires, "100");
    }

    private static void sellThroughTheLedger(ParityScene scene, long purchase, int partner, long account, String uom, String status, LocalDateTime expires, String balance) {
        UnitOfWork unit = new UnitOfWork(scene.lab.ledger());
        stage(unit, purchase, partner, account, uom, status, expires, balance);
        unit.commit("the BSS's sale through the shared ledger");
    }

    /** The same purchase under another partner, through the shared ledger (the ledger's own row is never changed in place). */
    private static void moveThePurchase(ParityScene scene, long purchase, int partner) {
        UnitOfWork unit = new UnitOfWork(scene.lab.ledger());
        LedgerPurchase was = unit.read(RES_2, Books.PURCHASE, purchase);
        unit.update(RES_2, Books.PURCHASE, purchase, LedgerPurchase.made(purchase, was.getIdPackage(), partner, was.getPurchaseDate(), was.getExpireDate(), was.getPrice()));
        unit.commit("purchase " + purchase + " moved to partner " + partner);
    }

    private static void stage(UnitOfWork unit, long purchase, int partner, long account, String uom, String status, LocalDateTime expires, String balance) {
        LedgerPurchase sold = LedgerPurchase.made(purchase, 1, partner, LocalDateTime.of(2026, 1, 1, 0, 0), expires, BigDecimal.ZERO);
        sold.setStatus(status);
        unit.insert(RES_2, Books.PURCHASE, purchase, sold);
        LedgerAccount row = new LedgerAccount();
        row.setId(account);
        row.setIdpackagePurchase(purchase);
        row.setName(uom + "-" + account);
        row.setUom(uom);
        row.setBalanceBefore(BigDecimal.ZERO);
        row.setBalanceAfter(new BigDecimal(balance));
        row.setLastAmount(new BigDecimal(balance));
        unit.insert(RES_2, Books.ACCOUNT, account, row);
    }
}
