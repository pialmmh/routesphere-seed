package com.telcobright.seed.switchledger.internal;

import com.telcobright.memledger.api.MemLedger;
import com.telcobright.rtc.domainmodel.LevelAdmission;
import com.telcobright.rtc.domainmodel.mysqlentity.PackageAccount;
import com.telcobright.rtc.domainmodel.mysqlentity.Partner;
import com.telcobright.rtc.domainmodel.nonentity.Tenant;
import com.telcobright.seed.switchledger.LedgerLab;
import com.telcobright.seed.switchledger.api.LedgerAccount;
import com.telcobright.seed.switchledger.api.LedgerPurchase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * I310 · the switch ledger's own part: the accounts a lane NAMED, read by their keys ({@link Purchases#accountsNamed}), and the partner → accounts
 * index of the lanes that LIST ({@link Purchases#accountsOf}) under many threads at once (w14) — on a real MemLedger over H2.
 */
class NamedAccountsOfTheLedgerTest {

    private static final int PARTNER = 4, OTHER = 5;
    private static final Set<String> HELD = Set.of(Books.ACCOUNT, Books.RESERVE, Books.PURCHASE);

    private final LedgerLab lab = LedgerLab.open().schema("btcl").account("btcl", 30, 9, "TF_min", "5").account("btcl", 31, 9, "BDT", "7").account("btcl", 50, 12, "TF_min", "1")
        .purchaseTables().purchase("btcl", 9, PARTNER, "2030-01-01 00:00:00").purchase("btcl", 12, OTHER, "2030-01-01 00:00:00")
        .asLedgerDb(List.of("packageaccount", "packageaccountreserve", "packagepurchase"), List.of("packageaccountreserve"), 5_000);

    @AfterEach
    void close() { lab.close(); }

    @Test
    void theNamedAccounts_inTheGivenOrder_eachOnce_onlyTheBuyersOwnActiveOnes_copiesWithTheirExpiry() {
        Purchases purchases = purchasesOver(lab.start());
        sell(40, PARTNER, 60, "SUSPENDED");

        List<PackageAccount> named = purchases.accountsNamed(buyer(), Arrays.asList(31L, null, 50L, 30L, 999L, 31L, 60L)).orElseThrow();

        assertThat(named).extracting(PackageAccount::getId).as("another partner's (50), one not held (999) and a suspended purchase's (60) are left out").containsExactly(31L, 30L);
        assertThat(named.get(1).getExpireDate()).as("with its purchase's expiry").isEqualTo(LocalDateTime.of(2030, 1, 1, 0, 0));
        named.get(1).setBalanceAfter(new BigDecimal("999"));
        assertThat(lab.cachedBalance("btcl", 30)).as("a copy: the cached row is never handed out").isEqualByComparingTo("5");
        assertThat(purchases.accountsNamed(buyer(), List.of()).orElseThrow()).isEmpty();
    }

    @Test
    void aLedgerThatCachesNoPurchases_cannotSay() {
        MemLedger memLedger = lab.start();

        assertThat(new Purchases(new Books(memLedger, Clock.systemUTC(), Set.of(Books.ACCOUNT, Books.RESERVE))).accountsNamed(buyer(), List.of(30L))).isEmpty();
    }

    /** Twenty rounds of 48 admissions asking for 48 new accounts of ONE partner at once, beside four that list its accounts without a pause. */
    @Test
    void w14_manyThreadsAddingToOnePartnersList_loseNone_andAListReadBesideThemIsWhole() throws Exception {
        Purchases purchases = purchasesOver(lab.start());
        assertThat(idsOf(purchases)).as("the index is made and kept").containsExactlyInAnyOrder(30L, 31L);
        int rounds = 20, atOnce = 48;
        ExecutorService pool = Executors.newFixedThreadPool(atOnce + 4);
        try {
            for (int round = 0; round < rounds; round++) {
                int base = 1_000 + round * atOnce;
                for (int i = 0; i < atOnce; i++) sell(base + i, PARTNER, base + i, "ACTIVE");
                oneRound(purchases, pool, base, atOnce);
            }
        } finally {
            pool.shutdownNow();
        }
        List<Long> all = idsOf(purchases);
        assertThat(all).as("no id lost").hasSize(2 + rounds * atOnce);
        assertThat(new HashSet<>(all)).as("none twice").hasSize(all.size());
    }

    private void oneRound(Purchases purchases, ExecutorService pool, int base, int atOnce) throws Exception {
        CyclicBarrier together = new CyclicBarrier(atOnce);
        AtomicBoolean done = new AtomicBoolean();
        List<Future<?>> adders = new ArrayList<>(), listers = new ArrayList<>();
        for (int i = 0; i < 4; i++) listers.add(pool.submit(() -> { while (!done.get()) assertThat(idsOf(purchases)).doesNotContainNull(); return null; }));
        for (int i = 0; i < atOnce; i++) {
            long account = base + i;
            adders.add(pool.submit(() -> { together.await(); assertThat(purchases.heldFor("btcl", PARTNER, account)).isTrue(); return null; }));
        }
        for (Future<?> adder : adders) adder.get();
        done.set(true);
        for (Future<?> lister : listers) lister.get();
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private static Purchases purchasesOver(MemLedger memLedger) { return new Purchases(new Books(memLedger, Clock.systemUTC(), HELD)); }

    private static List<Long> idsOf(Purchases purchases) { return purchases.accountsOf(buyer()).orElseThrow().stream().map(PackageAccount::getId).toList(); }

    /** A sale through the shared ledger: the rows land in the cache itself; no index is told. */
    private void sell(long purchase, int partner, long account, String status) {
        UnitOfWork unit = new UnitOfWork(lab.ledger());
        LedgerPurchase sold = LedgerPurchase.made(purchase, 1, partner, LocalDateTime.of(2026, 1, 1, 0, 0), LocalDateTime.of(2030, 1, 1, 0, 0), BigDecimal.ZERO);
        sold.setStatus(status);
        unit.insert("btcl", Books.PURCHASE, purchase, sold);
        LedgerAccount row = new LedgerAccount();
        row.setId(account);
        row.setIdpackagePurchase(purchase);
        row.setName("TF_min-" + account);
        row.setUom("TF_min");
        row.setBalanceBefore(BigDecimal.ZERO);
        row.setBalanceAfter(BigDecimal.TEN);
        row.setLastAmount(BigDecimal.TEN);
        unit.insert("btcl", Books.ACCOUNT, account, row);
        unit.commit("the BSS's sale through the shared ledger");
    }

    private static LevelAdmission buyer() {
        Partner partner = new Partner();
        partner.setIdPartner(PARTNER);
        return new LevelAdmission(0, new Tenant("btcl"), partner, null);
    }
}
