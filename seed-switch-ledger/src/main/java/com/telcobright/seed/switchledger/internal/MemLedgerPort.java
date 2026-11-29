package com.telcobright.seed.switchledger.internal;

import com.telcobright.seed.switchledger.spi.AnswersWithin;
import com.telcobright.rtc.domainmodel.LevelAdmission;
import com.telcobright.rtc.domainmodel.mysqlentity.PackageAccount;
import com.telcobright.seed.sessionflow.api.TierSettlement;
import com.telcobright.seed.sessionflow.spi.LedgerPort;
import com.telcobright.seed.sessionflow.spi.LedgerUnit;
import com.telcobright.seed.switchledger.api.Credit;
import com.telcobright.seed.switchledger.api.LiveBalance;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.function.Function;

/**
 * The base's {@link LedgerPort} over the switch's own MemLedger (ARCH-0077-A item 3) — the call switch's money, in the base's verbs,
 * exactly as routesphere-core {@code PrepaidServiceWithCompensation} moves it:
 *
 * <ul>
 *   <li><b>reserve</b> ({@code reserveBalance}, 78–184): under the account's lock, the LIVE row is read; a balance short of the amount is a
 *       refusal (empty, 94–102 — the reserve IS the affordability test, no separate balance read); else ONE reserve row keyed by the tier's
 *       reference is opened (133–157) or, for a later window of the same tier, grown (107–131) and the account is debited (159–174);</li>
 *   <li><b>settle</b> ({@code returnBalance}, 211–265, as {@code BalanceBillingService.settleAgainstReserve} applies it, 160–199): what was
 *       reserved less what the session finally costs goes back — in EITHER direction, a negative return is the extra debit of an overrun —
 *       and the row is deleted (254–255);</li>
 *   <li><b>release</b>: the whole of the row back, the row deleted — the same {@code returnBalance}.</li>
 *   <li><b>charge</b> (L2a, CHARGE_NOW: {@code debit}, 441–516): under the account's lock the LIVE row is read; short → refused (empty,
 *       nothing taken); zero → taken without a write (484–486); else the account is debited (489–501) — NO reserve row;</li>
 *   <li><b>refund</b> (L2a: the SMS's refund, {@code BalanceCheckRule.refund} 236–255 — a recharge): the given part of a charge credited
 *       back under the same lock, once per tier.</li>
 * </ul>
 *
 * <p>L2b: the moves themselves live in {@link SwitchUnit} — ONE unit of work, ONE WAL record. {@link #unit()} hands one out for a business
 * operation over every tier it touches (the engine's: every tier's hold, renewal or settlement at once); each verb here is a unit of one
 * move. Every verb is idempotent by its reference: a repeated reserve answers its first result ({@code repeated = true}) and debits
 * nothing; a repeated settle or release answers the first and moves nothing. The account is the tier's own ({@code level.getPackageAccountId()}
 * — none is the refusal {@code NO_ACCOUNT}), in the TIER's own schema. A MemLedger that does not answer is a {@link LedgerFault}, never a
 * refusal. In the process: {@link #slowestAnswerMs()} is 0; over a MemLedger that is elsewhere (ARCH-0117: {@code ledger.store: remote})
 * it is that ledger's own bound on one answer ({@link AnswersWithin}).
 */
public final class MemLedgerPort implements LedgerPort, LiveBalance {

    /** The ledger refused: the tier names no account. */
    public static final String NO_ACCOUNT = "NO_ACCOUNT";
    /** The ledger refused: the account the tier names is not held in its schema. */
    public static final String ACCOUNT_NOT_FOUND = "ACCOUNT_NOT_FOUND";

    private final Books books;
    private final AccountLocks locks;
    private final Answers answers = new Answers();
    /** ARCH-0119 road 1 · A hold as ONE call (a settle reads the hold's row: I324); null = the ledger is in the process or its one-call road is off. */
    private final OneCallMoves oneCall;
    private final Purchases purchases;
    private final CatalogIndex catalog;
    private final LedgerCrud crud;
    /** I266 · The merges run for an account a lane named that the cache did not hold. */
    private final java.util.concurrent.atomic.AtomicLong namedAccountMerges = new java.util.concurrent.atomic.AtomicLong();

    public MemLedgerPort(Books books, AccountLocks locks) {
        this.books = books;
        this.locks = locks;
        this.purchases = new Purchases(books);
        this.catalog = new CatalogIndex(books);
        this.crud = new LedgerCrud(books, locks, this::forgetTheIndexes);
        this.oneCall = OneCallMoves.over(books, answers);
    }

    /** How long one answer of the ledger may take: 0 in the process, the deadline of a ledger that is elsewhere. */
    @Override
    public long slowestAnswerMs() { return books.ledger() instanceof AnswersWithin elsewhere ? elsewhere.slowestAnswerMs() : 0; }

    /** New rows were merged (a reload, a tier added, a write through the CRUD): the partner index and the catalog are made again on the next ask. */
    private void forgetTheIndexes() {
        purchases.forgetTheIndex();
        catalog.forget();
    }

    /** §15 · The tier's catalog by key (packages, items by product key, purchases' packages, products) from the cache; empty = none cached. */
    @Override public Optional<ItemCatalog> catalogOf(LevelAdmission tier) { return catalog.of(tier == null ? null : tier.getDbName()); }

    /** C1 · The root's cached ledger: this port is ONE root's, so the root is not asked. */
    @Override public Optional<com.telcobright.seed.sessionflow.api.CachedLedger> cachedLedgerOf(String root) { return Optional.of(crud); }

    /** C1 · The cached ledger itself — the owned port puts its gate around it; the credit door shares it (one memory, one index told). */
    public LedgerCrud crud() { return crud; }

    /** L2b · ONE unit over every tier a business operation touches: lock all, move all, ONE record. */
    @Override public LedgerUnit unit() { return new SwitchUnit(books, locks, answers); }

    @Override
    public Optional<Reservation> reserve(LevelAdmission level, BigDecimal amount, String reference) {
        if (oneCall != null) {
            OneCallMoves.Made<Optional<Reservation>> made = oneCall.reserve(level, amount, reference);
            if (made.here()) return made.value();
        }
        return oneMove("hold " + amount + " under " + reference, u -> u.reserve(level, amount, reference, Long.MAX_VALUE));
    }

    /** I324 · Always the unit: the settlement gives back what the hold's ROW holds less the charged, and only the unit reads the row. */
    @Override
    public TierSettlement settle(LevelAdmission level, BigDecimal charged) {
        return oneMove("settle " + level.getDebitReference(), u -> u.settle(level, charged));
    }

    /** I324 · What the hold's ROW holds is the charge: nothing moves, the row dies. */
    @Override
    public TierSettlement settleAsHeld(LevelAdmission level) { return oneMove("settle " + level.getDebitReference(), u -> u.settleAsHeld(level)); }

    @Override
    public void release(LevelAdmission level, String why) { oneMove("release " + level.getDebitReference(), u -> { u.release(level, why); return null; }); }

    @Override
    public Optional<Reservation> charge(LevelAdmission level, BigDecimal amount, String reference) {
        return oneMove("charge " + amount + " under " + reference, u -> u.charge(level, amount, reference));
    }

    @Override
    public TierSettlement refund(LevelAdmission level, BigDecimal amount, String why) {
        return oneMove("refund " + amount + " of " + level.getDebitReference(), u -> u.refund(level, amount, why));
    }

    /** One move = one unit: its account's lock, its rows staged, ONE record (nothing when the move staged nothing). */
    private <T> T oneMove(String what, Function<SwitchUnit, T> move) {
        try (SwitchUnit unit = new SwitchUnit(books, locks, answers)) {
            T answer = move.apply(unit);
            unit.commit(what);
            return answer;
        }
    }

    // ── credit · reparent (L2a: the money roads; C1: over the cached ledger — one lock table with the verbs above) ──

    @Override
    public Credited credit(LevelAdmission account, BigDecimal amount, String reference) {
        return creditedOf(new Credit(crud).credit(account.getDbName(), SwitchUnit.accountOf(account), amount, reference));
    }

    /** The account moved onto another purchase; the cached ledger tells the partner → accounts index (its partner may be another's now). */
    @Override
    public Credited reparent(LevelAdmission account, long purchaseId) {
        return creditedOf(new Credit(crud).reparent(account.getDbName(), SwitchUnit.accountOf(account), purchaseId));
    }

    // ── L2b item 4 · purchases through the ledger; the partner's accounts from its cached purchases (S4) ──

    @Override
    public Purchased purchase(LevelAdmission buyer, Offer offer, String reference, Ids ids) { return purchases.purchase(buyer, offer, reference, ids); }

    @Override
    public Optional<java.util.List<PackageAccount>> accountsOf(LevelAdmission buyer) { return purchases.accountsOf(buyer); }

    /** I310 · The accounts a lane named, read by their keys: no list, no index. */
    @Override
    public Optional<java.util.List<PackageAccount>> accountsNamed(LevelAdmission buyer, java.util.List<Long> accountIds) { return purchases.accountsNamed(buyer, accountIds); }

    @Override
    public Optional<java.util.List<Purchase>> purchasesOf(LevelAdmission buyer) { return purchases.purchasesOf(buyer); }

    /** New rows were merged into the cache (a reload, a tier added): the partner → accounts index is made again on its next ask. */
    public void newRowsMerged() { forgetTheIndexes(); }

    // ── I266 · an account a lane named that the cache may not hold yet (the BSS's purchase, written by another client) ──

    /**
     * Held (the account and its purchase) → {@link NewRows#KNOWN}, nothing merged (this partner's account joins the partner index when it
     * lacked it). Not held → ONE merge of the rows written since the last look — here only over a ledger that takes out its own ghosts (a
     * recall-db: the merge is add-only, no gate needed); over any other the merge needs the gate the bootstrap road's port holds
     * ({@link OwnedMemLedgerPort}), so this bare port answers {@link NewRows#NOTHING_NEW}. A ledger that keeps no purchases: nothing new (the
     * walk's list is the tree's).
     */
    @Override
    public NewRows mergeIfUnknown(LevelAdmission tier, long accountId) {
        if (!looksUpNamedAccounts(tier)) return NewRows.NOTHING_NEW;
        NewRows known = knownOrNull(tier, accountId);
        if (known != null) return known;
        if (!NewRowsOfATier.takesOutItsOwnGhosts(books.ledger())) return NewRows.NOTHING_NEW;
        return mergedFor(tier, accountId, books.ledger());
    }

    /** The merges run for an account a lane named that the cache did not hold (the operations' view; a test's). */
    public long mergesForNamedAccounts() { return namedAccountMerges.get(); }

    /** A tier whose partner's accounts this ledger lists (it keeps purchases): a named account is looked up. */
    boolean looksUpNamedAccounts(LevelAdmission tier) { return tier != null && tier.getDbName() != null && books.keepsPurchases(); }

    /** KNOWN when the account and its purchase are held (this partner's joins the partner index); null = not held. */
    NewRows knownOrNull(LevelAdmission tier, long accountId) {
        return purchases.heldFor(tier.getDbName(), tier.getPartnerId(), accountId) ? NewRows.KNOWN : null;
    }

    /**
     * ONE merge of the rows written since the last look (the caller holds the gate when this ledger's ghosts are taken out here), the
     * indexes made again, then the account asked again. Not found after a reload that read only part of the rows = the store's failure,
     * never "not found". Any failure = a fault on the wire.
     */
    NewRows mergedFor(LevelAdmission tier, long accountId, com.telcobright.memledger.api.MemLedger memLedger) {
        try {
            NewRowsOfATier.Merged merged = NewRowsOfATier.mergeRead(memLedger);
            newRowsMerged();
            namedAccountMerges.incrementAndGet();
            boolean held = knownOrNull(tier, accountId) != null;
            if (!held && !merged.complete()) throw new IllegalStateException("the reload read only part of the rows: " + merged.failures());
            return new NewRows(held, true);
        } catch (LedgerFault fault) {
            throw fault.onTheWire() ? fault : LedgerFault.ofALedgerOnTheWire(fault.getMessage(), fault);
        } catch (RuntimeException e) {
            throw LedgerFault.ofALedgerOnTheWire("the switch ledger could not merge the rows written since its last look (account " + accountId + " of "
                + tier.getDbName() + "): " + e.getMessage(), e);
        }
    }

    private static Credited creditedOf(Credit.Credited done) { return new Credited(done.accountId(), done.before(), done.after(), done.purchaseId()); }

    // ── the peek (3b) ───────────────────────────────────────────────────────

    @Override
    public Optional<BigDecimal> balanceOf(LevelAdmission level) {
        Long accountId = level.getPackageAccountId();
        if (accountId == null || level.getDbName() == null) return Optional.empty();
        PackageAccount live = books.liveAccount(level.getDbName(), accountId);
        return live == null ? Optional.empty() : Optional.of(Books.balanceOf(live));
    }
}
