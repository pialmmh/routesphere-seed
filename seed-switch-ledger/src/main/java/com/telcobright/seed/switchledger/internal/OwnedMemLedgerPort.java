package com.telcobright.seed.switchledger.internal;

import com.telcobright.memledger.api.MemLedger;
import com.telcobright.rtc.domainmodel.LevelAdmission;
import com.telcobright.seed.sessionflow.api.TierSettlement;
import com.telcobright.seed.sessionflow.spi.LedgerPort;
import com.telcobright.seed.sessionflow.spi.LedgerUnit;
import com.telcobright.seed.switchledger.api.Doorbell;
import com.telcobright.seed.switchledger.api.LedgerDb;
import com.telcobright.seed.switchledger.api.LiveBalance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * The switch ledger's port over a MemLedger the {@code SwitchLedgerMaker} opened for one root. Every verb is the port's, run through a gate:
 * a verb holds it shared, a NEW TIER's load holds it alone — so a tier created live (R10, item 13) is loaded between the root's money
 * moves, never under a session's reserve. The same tier twice is one load; a tier the ledger was built over is none. P1-G: after the
 * tier's schema, the rows it brought beside it (its own account at its parent) are merged too ({@code NewRowsOfATier}). Closing the port shuts
 * the MemLedger down (its WAL consumer stops) — the bootstrap road closes it with the engine.
 */
public final class OwnedMemLedgerPort implements LedgerPort, LiveBalance, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(OwnedMemLedgerPort.class);

    private final MemLedgerPort port;
    private final MemLedger memLedger;
    private final Predicate<String> loader;
    private final Set<String> tiers = ConcurrentHashMap.newKeySet();
    private final ReentrantReadWriteLock gate = new ReentrantReadWriteLock();
    /** P1-J · The default spacing of two merges of the root's new rows. */
    public static final long DEFAULT_MERGE_SPACING_MS = 5_000;
    private final CoalescedMerges merges;
    /** L2b item 3 · The root's ledger DB (its tables, its signals); null = the two tables, every tree's reload merges (before L2b). */
    private final LedgerDb ledgerDb;
    /** What the MemLedger holds for its life (the embedded store's bookmark lock), given back after its shutdown; null = nothing. */
    private final AutoCloseable heldForItsLife;

    /**
     * @param tiers  the tier schemas the MemLedger was built over
     * @param loader loads ONE new tier schema into the MemLedger (true = loaded now): {@link AddTierLive}
     */
    public OwnedMemLedgerPort(MemLedgerPort port, MemLedger memLedger, Collection<String> tiers, Predicate<String> loader) {
        this(port, memLedger, tiers, loader, DEFAULT_MERGE_SPACING_MS);
    }

    /** P1-J · The same, two merges of the root's new rows at least {@code mergeSpacingMs} apart ({@code ledger.merge-spacing-sec}). */
    public OwnedMemLedgerPort(MemLedgerPort port, MemLedger memLedger, Collection<String> tiers, Predicate<String> loader, long mergeSpacingMs) {
        this(port, memLedger, tiers, loader, mergeSpacingMs, null);
    }

    /**
     * L2b item 3 · The same over a ledger DB: its doorbell's rings decide (an INSERT on a cached table → a reload of new rows, coalesced; a
     * catch-up word → the same; a tier it lacks → loaded); a tree's reload alone merges nothing (S2: a ring of a rule or a campaign no
     * longer re-reads every cached table of every tier).
     */
    public OwnedMemLedgerPort(MemLedgerPort port, MemLedger memLedger, Collection<String> tiers, Predicate<String> loader, long mergeSpacingMs, LedgerDb ledgerDb) {
        this(port, memLedger, tiers, loader, mergeSpacingMs, ledgerDb, null);
    }

    /** Item (b) · The same, owning what the MemLedger holds for its life (the embedded store's bookmark lock): given back after its shutdown. */
    public OwnedMemLedgerPort(MemLedgerPort port, MemLedger memLedger, Collection<String> tiers, Predicate<String> loader, long mergeSpacingMs, LedgerDb ledgerDb,
                              AutoCloseable heldForItsLife) {
        this.heldForItsLife = heldForItsLife;
        this.ledgerDb = ledgerDb;
        this.port = port;
        this.memLedger = memLedger;
        this.loader = loader;
        this.tiers.addAll(tiers);
        this.merges = new CoalescedMerges(mergeSpacingMs, this::mergeTheNewRowsAlone, System::currentTimeMillis, "switch-ledger");
    }

    @Override public Optional<Reservation> reserve(LevelAdmission level, BigDecimal amount, String reference) { return shared(() -> port.reserve(level, amount, reference)); }

    @Override
    public Optional<Reservation> reserve(LevelAdmission level, BigDecimal amount, String reference, long withinMs) {
        return shared(() -> port.reserve(level, amount, reference, withinMs));
    }

    @Override public TierSettlement settle(LevelAdmission level, BigDecimal charged) { return shared(() -> port.settle(level, charged)); }

    /** I324 · The row says what is held (a wrapper that kept the SPI's default would settle at the session's own total). */
    @Override public TierSettlement settleAsHeld(LevelAdmission level) { return shared(() -> port.settleAsHeld(level)); }

    @Override public void release(LevelAdmission level, String why) { shared(() -> { port.release(level, why); return null; }); }

    /** L2a's verbs, through the gate too (L2b: they were not delegated — a CHARGE_NOW lane or a credit road on the bootstrap kit was refused). */
    @Override public Optional<Reservation> charge(LevelAdmission level, BigDecimal amount, String reference) { return shared(() -> port.charge(level, amount, reference)); }

    @Override public TierSettlement refund(LevelAdmission level, BigDecimal amount, String why) { return shared(() -> port.refund(level, amount, why)); }

    @Override public Credited credit(LevelAdmission account, BigDecimal amount, String reference) { return shared(() -> port.credit(account, amount, reference)); }

    @Override public Credited reparent(LevelAdmission account, long purchaseId) { return shared(() -> port.reparent(account, purchaseId)); }

    @Override public Purchased purchase(LevelAdmission buyer, Offer offer, String reference, Ids ids) { return shared(() -> port.purchase(buyer, offer, reference, ids)); }

    @Override public Optional<List<com.telcobright.rtc.domainmodel.mysqlentity.PackageAccount>> accountsOf(LevelAdmission buyer) { return shared(() -> port.accountsOf(buyer)); }

    /** I310 · The accounts a lane named, under the gate like every read. */
    @Override public Optional<List<com.telcobright.rtc.domainmodel.mysqlentity.PackageAccount>> accountsNamed(LevelAdmission buyer, List<Long> accountIds) {
        return shared(() -> port.accountsNamed(buyer, accountIds));
    }

    /**
     * I266 · An account a lane named that the cache may not hold yet (the BSS's purchase, written by another client after the partner's
     * first admission made its index): held → {@link NewRows#KNOWN}, nothing merged ({@link MemLedgerPort#mergeIfUnknown}). Not held → the
     * rows written since the last look merged ONCE under the write gate (the tree reload's merge, ghosts taken out with no money move
     * meanwhile — any ledger), then asked again. A merge that ran meanwhile for another ask is not run twice: held after the gate = KNOWN.
     * Never under this thread's own read of the gate (a read is never upgraded: the write would wait forever) — refused in words.
     */
    @Override
    public NewRows mergeIfUnknown(LevelAdmission tier, long accountId) {
        if (!port.looksUpNamedAccounts(tier)) return NewRows.NOTHING_NEW;
        NewRows known = shared(() -> port.knownOrNull(tier, accountId));
        if (known != null) return known;
        if (gate.getReadHoldCount() > 0) throw new LedgerFault("the switch ledger was asked to merge new rows for account " + accountId + " of "
            + tier.getDbName() + " under its own read gate (a unit or a read in progress on this thread): a merge never runs there");
        return mergedUnderTheGate(tier, accountId);
    }

    /** I266 · The merges run for an account a lane named that the cache did not hold (the operations' view; a test's). */
    public long mergesForNamedAccounts() { return port.mergesForNamedAccounts(); }

    private NewRows mergedUnderTheGate(LevelAdmission tier, long accountId) {
        gate.writeLock().lock();
        try {
            NewRows meanwhile = port.knownOrNull(tier, accountId);          // another ask's merge brought it while this one waited for the gate
            return meanwhile != null ? meanwhile : port.mergedFor(tier, accountId, memLedger);
        } finally {
            gate.writeLock().unlock();
        }
    }

    @Override public Optional<List<Purchase>> purchasesOf(LevelAdmission buyer) { return shared(() -> port.purchasesOf(buyer)); }
    /** §15 · The tier's catalog by key, under the gate like every read (a reload replaces the snapshot behind it). */
    @Override public Optional<ItemCatalog> catalogOf(LevelAdmission tier) { return shared(() -> port.catalogOf(tier)); }

    /** C1 · The root's cached ledger behind the gate: every read and every commit holds it shared — a new tier never loads under a unit. */
    @Override public Optional<com.telcobright.seed.sessionflow.api.CachedLedger> cachedLedgerOf(String root) { return Optional.of(port.crud().within(gate.readLock())); }

    /** L2b · A unit holds the gate shared from its opening to its close: a new tier never loads under a unit's locks. */
    @Override
    public LedgerUnit unit() {
        gate.readLock().lock();
        try {
            return new GatedUnit(port.unit(), gate.readLock()::unlock);
        } catch (RuntimeException e) {
            gate.readLock().unlock();
            throw e;
        }
    }

    @Override public long slowestAnswerMs() { return port.slowestAnswerMs(); }

    @Override public Optional<BigDecimal> balanceOf(LevelAdmission level) { return shared(() -> port.balanceOf(level)); }

    /**
     * A reseller tier created live under this root: its schema loaded ONCE, with no money move of this root running meanwhile. A load that
     * fails is said once (the tier's money is refused until a later word or the next start loads it) — the root's other tiers go on.
     */
    @Override
    public void tierAdded(String tierDb) {
        if (tierDb == null || tiers.contains(tierDb)) return;
        gate.writeLock().lock();
        try {
            if (!tiers.contains(tierDb)) loadAlone(tierDb);
        } finally {
            gate.writeLock().unlock();
        }
    }

    /** The tier's schema is in the MemLedger — built over at the start, or loaded live; false after a load that was said, so the gate hands it again. */
    @Override public boolean tierLoaded(String tierDb) { return tierDb != null && tiers.contains(tierDb); }

    private void loadAlone(String tierDb) {
        try {
            loader.test(tierDb);
            tiers.add(tierDb);
            log.info("the switch ledger loaded the tier schema {} live (between the root's money moves)", tierDb);
        } catch (RuntimeException e) {
            log.error("the switch ledger did NOT load the tier schema {} live: {}", tierDb, e.getMessage());
            return;
        }
        mergeTheRowsBeside(tierDb);
    }

    /** P1-G · The tier's rows outside its own schema — its own account at its parent — merged too, no settled reserve brought back. */
    private void mergeTheRowsBeside(String tierDb) {
        try {
            int rows = NewRowsOfATier.merge(memLedger);
            port.newRowsMerged();
            log.info("the switch ledger merged {} new row(s) beside the tier {} (its own account at its parent among them)", rows, tierDb);
        } catch (RuntimeException e) {
            log.error("the switch ledger did NOT merge the new rows beside the tier {} — its account at its parent stays unknown until the next start: {}", tierDb, e.getMessage());
        }
    }

    /**
     * P1-J · The root's tree was reloaded — the doorbell's ring (a purchase wrote accounts), a {@code tenant_created}, a root served, the
     * backstop: the rows written since the ledger last looked (an account made AFTER its tier existed) are merged — at most one merge per
     * spacing, the first at once on the reloading thread, the rest of a burst ONE merge at the end of the spacing; under the write gate
     * (the root's money moves wait for it, never run under it), ghost reserves taken out ({@code NewRowsOfATier}).
     */
    @Override public void treeReloaded() { if (ledgerDb == null) merges.ask(); }

    /** L2b item 3 · A ring of the root's doorbell, read by its ledger DB: the tiers it lacks loaded, then (if asked) one coalesced reload. */
    @Override
    public void doorbell(String what, List<String> changes) {
        if (ledgerDb == null) return;
        LedgerDb.Decision asked = ledgerDb.decide(new Doorbell(what, changes), Set.copyOf(tiers));
        asked.tiersToAdd().forEach(this::tierAdded);
        if (asked.reload()) merges.ask();
    }

    /** The merges of the root's new rows run so far (the operations' view; a test's). */
    public long mergesRun() { return merges.runs(); }

    /**
     * The MemLedger shut down, once (its own flag makes a second close nothing); the merges stopped first; what it held given back last —
     * only after a shutdown that returned (one that throws may leave its WAL consumer writing the bookmark row: the process's end gives it
     * back), and only once its WAL consumer has ended ({@link #giveBackOnceItsConsumerEnded}).
     */
    @Override
    public void close() {
        merges.close();
        memLedger.shutdown();
        giveBackOnceItsConsumerEnded(memLedger, heldForItsLife);
    }

    /**
     * What a MemLedger held for its life (the embedded store's bookmark lock), given back once the ledger is down AND its WAL consumer — the
     * writer of the bookmark row — has ended: at once when it has; else said as an ERROR and given back by a keeper the moment that consumer
     * ends (the process's end gives it back too). mem-ledger's shutdown returns after 5 s even while its consumer is inside a batch.
     */
    public static void giveBackOnceItsConsumerEnded(MemLedger memLedger, AutoCloseable heldForItsLife) {
        if (heldForItsLife == null) return;
        Optional<Thread> consumer = LedgerConsumer.stillRunning(memLedger);
        if (consumer.isEmpty()) {
            release(heldForItsLife);
            return;
        }
        log.error("the MemLedger's WAL consumer ({}) still writes after its shutdown returned: what the ledger held — its bookmark lock — is given back only"
            + " when that consumer ends (until then no other ledger, recall-db included, takes the bookmark row)", consumer.get().getName());
        Thread.ofPlatform().daemon().name("bookmark-lock-keeper").start(() -> releaseAfter(consumer.get(), heldForItsLife));
    }

    private static void releaseAfter(Thread consumer, AutoCloseable heldForItsLife) {
        boolean interrupted = false;
        while (consumer.isAlive()) {
            try {
                consumer.join();
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        log.info("the MemLedger's WAL consumer ({}) ended: what the ledger held is given back", consumer.getName());
        release(heldForItsLife);
        if (interrupted) Thread.currentThread().interrupt();
    }

    /** What a MemLedger held for its life, given back once it is down; a failure is said, never thrown (the shutdown is done). */
    private static void release(AutoCloseable heldForItsLife) {
        if (heldForItsLife == null) return;
        try {
            heldForItsLife.close();
        } catch (Exception e) {
            log.warn("what the switch ledger held for its life was not given back cleanly: {}", e.toString());
        }
    }

    private void mergeTheNewRowsAlone() {
        gate.writeLock().lock();
        try {
            int rows = NewRowsOfATier.merge(memLedger);
            port.newRowsMerged();
            if (rows > 0) log.info("the switch ledger merged {} new row(s) after its tree was reloaded (an account written after its tier)", rows);
        } catch (RuntimeException e) {
            log.error("the switch ledger did NOT merge the rows written since its last look (its tree was reloaded): {}", e.getMessage());
        } finally {
            gate.writeLock().unlock();
        }
    }

    private <T> T shared(Supplier<T> verb) {
        gate.readLock().lock();
        try {
            return verb.get();
        } finally {
            gate.readLock().unlock();
        }
    }
}
