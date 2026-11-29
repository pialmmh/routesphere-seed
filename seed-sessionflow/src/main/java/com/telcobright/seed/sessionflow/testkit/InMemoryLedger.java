package com.telcobright.seed.sessionflow.testkit;

import com.telcobright.rtc.domainmodel.LevelAdmission;
import com.telcobright.seed.sessionflow.api.TierSettlement;
import com.telcobright.seed.sessionflow.spi.LedgerPort;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.LongConsumer;

/**
 * A ledger in memory, for the tests of every product on the call flow: one balance per (tenant, partner), and the three
 * verbs with their real rules — a reserve holds, a settle keeps the charge and gives the rest back (or takes the
 * shortfall), a release gives everything back, and every verb moves money once per reference.
 *
 * <p>It can be told to fail like a real ledger: {@link #faultOn} (it does not answer), {@link #refuseOn} (it refuses
 * with a code of its own), {@link #slowOn} (it takes time; a caller that waits less gets no answer),
 * {@link #failSettlements}. {@link #openReserves()} is the leak check: after every call has ended it must be zero.
 *
 * <p><b>Two ledgers exist, and this stands in for either.</b> {@code new InMemoryLedger()} is the ledger that picks the account
 * ITSELF (orchestrix's road 16): a tier is charged on its partner, and an account only when one is funded here. {@link #accountKeyed()}
 * is the SWITCH's own ledger (seed-switch-ledger): a tier pays from the account its rating step named and is REFUSED when it names
 * none. A flow that will run on the switch ledger tells its stories on the second — the first would book on the partner and hide
 * that refusal.
 */
public final class InMemoryLedger implements LedgerPort {

    /** One line of what the ledger was asked. */
    public record Entry(String verb, String reference, String tenant, int partnerId, BigDecimal amount, String note) {}

    private final Map<String, BigDecimal> balances = new HashMap<>();
    private final Map<String, String> units = new HashMap<>();
    private final Map<String, Reservation> reservesByReference = new HashMap<>();
    private final Map<String, BigDecimal> heldByTier = new HashMap<>();
    private final Map<String, TierSettlement> closedTiers = new HashMap<>();
    private final Set<String> faulting = new HashSet<>();
    private final Map<String, String> refusing = new HashMap<>();
    private final List<Entry> journal = new CopyOnWriteArrayList<>();
    private final Map<String, Integer> asked = new HashMap<>();
    private final Map<String, Long> slow = new HashMap<>();
    private final Map<String, Long> timeGiven = new HashMap<>();
    private LongConsumer timePasses = InMemoryLedger::sleep;
    private boolean settlementsFail;
    private final boolean accountKeyed;

    /** The switch ledger's two refusals, in its own words (seed-switch-ledger's {@code MemLedgerPort}; a test there holds them equal). */
    public static final String NO_ACCOUNT = "NO_ACCOUNT";
    public static final String ACCOUNT_NOT_FOUND = "ACCOUNT_NOT_FOUND";

    /** The ledger that picks the account itself (orchestrix's road 16): one balance per (tenant, partner). */
    public InMemoryLedger() { this(false); }

    private InMemoryLedger(boolean accountKeyed) { this.accountKeyed = accountKeyed; }

    /** I266 · This ledger holds every row it will ever see (no other client writes it): nothing to merge, decided — said nowhere. */
    @Override public NewRows mergeIfUnknown(com.telcobright.rtc.domainmodel.LevelAdmission tier, long accountId) { return NewRows.NOTHING_NEW; }

    /**
     * The SWITCH's own ledger in memory (seed-switch-ledger's shape): a tier pays from the ACCOUNT its rating step named
     * ({@code level.getPackageAccountId()}) in its own tier — never from "the partner". A tier that names none is refused
     * {@link #NO_ACCOUNT}; one that names an account this ledger does not hold, {@link #ACCOUNT_NOT_FOUND}. Fund it with
     * {@link #fundAccount(String, long, String, String)}: the switch ledger keys an account by its tier and its id alone.
     */
    public static InMemoryLedger accountKeyed() { return new InMemoryLedger(true); }

    // ── setting the scene ───────────────────────────────────────────────────

    /** Give a partner money ({@code BDT}). */
    public synchronized InMemoryLedger fund(String tenant, int partnerId, String amount) { return fund(tenant, partnerId, amount, "BDT"); }

    /** Give a partner a balance in a unit of its own ({@code TF_min}, {@code OTH_ea}). */
    public synchronized InMemoryLedger fund(String tenant, int partnerId, String amount, String uom) {
        balances.put(keyOf(tenant, partnerId), new BigDecimal(amount));
        units.put(keyOf(tenant, partnerId), uom);
        return this;
    }

    /** From now on the ledger does not answer for this partner (a {@link LedgerFault}). */
    public synchronized void faultOn(String tenant, int partnerId) { faulting.add(keyOf(tenant, partnerId)); }

    /** From now on the ledger refuses this partner with a code of its own (a {@link LedgerRefusal}). */
    public synchronized void refuseOn(String tenant, int partnerId, String code) { refusing.put(keyOf(tenant, partnerId), code); }

    /**
     * From now on a reserve of this partner takes {@code millis}. A caller that gives it less time waits its own time
     * and gets no answer (a {@link LedgerFault}); the money is not moved.
     */
    public synchronized InMemoryLedger slowOn(String tenant, int partnerId, long millis) {
        slow.put(keyOf(tenant, partnerId), millis);
        return this;
    }

    /**
     * How the time of a slow answer passes. By default the ledger really sleeps; a test with a clock of its own hands
     * that clock's "advance" here, and no test waits.
     */
    public synchronized InMemoryLedger timePassesBy(LongConsumer advanceMillis) {
        this.timePasses = advanceMillis;
        return this;
    }

    /** From now on the ledger does not take a settlement or a release. */
    public synchronized void failSettlements(boolean fail) { this.settlementsFail = fail; }

    public synchronized void heal() {
        faulting.clear();
        refusing.clear();
        slow.clear();
        settlementsFail = false;
    }

    // ── looking at it ───────────────────────────────────────────────────────

    public synchronized BigDecimal balanceOf(String tenant, int partnerId) {
        return balances.getOrDefault(keyOf(tenant, partnerId), BigDecimal.ZERO);
    }

    /** One ACCOUNT of a partner (a purchase), with its own balance: a tier charged on it ({@code chargeAccountId}) moves its money, not the partner's. */
    public synchronized InMemoryLedger fundAccount(String tenant, int partnerId, long accountId, String amount) {
        balances.put(accountKeyOf(tenant, partnerId, accountId), new BigDecimal(amount));
        return this;
    }

    public synchronized BigDecimal balanceOfAccount(String tenant, int partnerId, long accountId) {
        return balances.getOrDefault(accountKeyOf(tenant, partnerId, accountId), BigDecimal.ZERO);
    }

    /** One account of a tier by its id ALONE, as the switch ledger holds it: its balance and its unit ({@link #accountKeyed()}). */
    public synchronized InMemoryLedger fundAccount(String tenant, long accountId, String amount, String uom) {
        balances.put(accountKey(tenant, accountId), new BigDecimal(amount));
        units.put(accountKey(tenant, accountId), uom);
        return this;
    }

    /** The balance of an account funded by its id alone ({@link #accountKeyed()}). */
    public synchronized BigDecimal balanceOfAccount(String tenant, long accountId) {
        return balances.getOrDefault(accountKey(tenant, accountId), BigDecimal.ZERO);
    }

    /** Reserves that were neither settled nor released. Zero when no call is live. */
    public synchronized int openReserves() { return heldByTier.size(); }

    public List<Entry> journal() { return List.copyOf(journal); }

    /** How often a verb MOVED money ({@code reserve}, {@code settle}, {@code release}; {@code refused} = a reserve that could not be paid). */
    public long count(String verb) { return journal.stream().filter(e -> e.verb().equals(verb)).count(); }

    /** The time the pipeline gave the ledger for this reference ({@code Long.MAX_VALUE} = no limit); null = never asked with a limit. */
    public synchronized Long timeGivenFor(String reference) { return timeGiven.get(reference); }

    /** How often a verb was ASKED, a repeat of the same reference included: a pipeline that settles a tier twice shows here. */
    public synchronized int timesAsked(String verb) { return asked.getOrDefault(verb, 0); }

    // ── the three verbs ─────────────────────────────────────────────────────

    /** The reserve as the pipeline asks it: within the time the call's admission has left. */
    @Override
    public Optional<Reservation> reserve(LevelAdmission level, BigDecimal amount, String reference, long withinMs) {
        long takes = takesFor(level, reference, withinMs);
        if (takes > 0) timePasses.accept(Math.min(takes, withinMs));
        if (takes > withinMs) throw noAnswer(level, takes, withinMs);
        return reserve(level, amount, reference);
    }

    private synchronized long takesFor(LevelAdmission level, String reference, long withinMs) {
        timeGiven.put(reference, withinMs);
        return slow.getOrDefault(keyOf(level.getDbName(), level.getPartnerId()), 0L);
    }

    private synchronized LedgerFault noAnswer(LevelAdmission level, long takes, long withinMs) {
        asked.merge("reserve", 1, Integer::sum);
        return new LedgerFault("the ledger did not answer within " + withinMs + " ms (scripted: it takes " + takes + " ms) for "
            + keyOf(level.getDbName(), level.getPartnerId()));
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public synchronized Optional<Reservation> reserve(LevelAdmission level, BigDecimal amount, String reference) {
        asked.merge("reserve", 1, Integer::sum);
        String key = keyOf(level.getDbName(), level.getPartnerId());
        if (faulting.contains(key)) throw new LedgerFault("the ledger did not answer (scripted) for " + key);
        if (refusing.containsKey(key)) throw new LedgerRefusal(refusing.get(key), "scripted for " + key);
        Reservation seen = reservesByReference.get(reference);
        if (seen != null) return Optional.of(new Reservation(seen.account(), seen.uom(), seen.reserved(), seen.balanceBefore(), seen.balanceAfter(), true));
        String money = moneyKeyOf(level);
        BigDecimal before = balances.getOrDefault(money, BigDecimal.ZERO);
        if (before.compareTo(amount) < 0) {
            note("refused", reference, level, amount, "balance " + before + " on " + money);
            return Optional.empty();
        }
        BigDecimal after = before.subtract(amount);
        balances.put(money, after);
        Reservation held = new Reservation(accountOf(money), units.getOrDefault(money, units.getOrDefault(key, "BDT")), amount, before, after, false);
        reservesByReference.put(reference, held);
        heldByTier.merge(tierOf(reference), amount, BigDecimal::add);
        note("reserve", reference, level, amount, null);
        return Optional.of(held);
    }

    @Override
    public synchronized TierSettlement settle(LevelAdmission level, BigDecimal charged) {
        asked.merge("settle", 1, Integer::sum);
        String tier = level.getDebitReference();
        TierSettlement done = closedTiers.get(tier);
        if (done != null) return done;
        if (settlementsFail) throw new LedgerFault("the ledger did not take the settlement (scripted) of " + tier);
        String key = moneyKeyOf(level);
        BigDecimal held = heldByTier.remove(tier);
        if (held == null) held = BigDecimal.ZERO;
        BigDecimal after = balances.getOrDefault(key, BigDecimal.ZERO).add(held.subtract(charged));
        balances.put(key, after);
        TierSettlement settlement = new TierSettlement(level.getLevelIndex(), held, charged, held.subtract(charged), after, true, null);
        closedTiers.put(tier, settlement);
        note("settle", tier, level, charged, "returned " + held.subtract(charged));
        return settlement;
    }

    /** I324 · What this ledger holds under the tier's reference is its cost: nothing comes back. */
    @Override
    public synchronized TierSettlement settleAsHeld(LevelAdmission level) {
        BigDecimal held = heldByTier.get(level.getDebitReference());
        return settle(level, held == null ? TierSettlement.reservedOf(level) : held);
    }

    @Override
    public synchronized void release(LevelAdmission level, String why) {
        asked.merge("release", 1, Integer::sum);
        String tier = level.getDebitReference();
        if (closedTiers.containsKey(tier)) return;
        if (settlementsFail) throw new LedgerFault("the ledger did not take the release (scripted) of " + tier);
        String key = moneyKeyOf(level);
        BigDecimal held = heldByTier.remove(tier);
        if (held == null) held = BigDecimal.ZERO;
        BigDecimal after = balances.getOrDefault(key, BigDecimal.ZERO).add(held);
        balances.put(key, after);
        closedTiers.put(tier, new TierSettlement(level.getLevelIndex(), held, BigDecimal.ZERO, held, after, true, why));
        note("release", tier, level, held, why);
    }

    private void note(String verb, String reference, LevelAdmission level, BigDecimal amount, String text) {
        journal.add(new Entry(verb, reference, level.getDbName(), level.getPartnerId(), amount, text));
    }

    /** A window's reserve ({@code <tier>#W2}) belongs to its tier's reference. */
    private static String tierOf(String reference) {
        int window = reference.indexOf("#W");
        return window < 0 ? reference : reference.substring(0, window);
    }

    private static String keyOf(String tenant, int partnerId) { return tenant + "#" + partnerId; }

    private static String accountKeyOf(String tenant, int partnerId, long accountId) { return keyOf(tenant, partnerId) + "@" + accountId; }

    private static String accountKey(String tenant, long accountId) { return tenant + "@" + accountId; }

    /** The balance a tier moves, by the ledger this one stands in for. */
    private String moneyKeyOf(LevelAdmission level) {
        return accountKeyed ? theAccountTheTierNamed(level) : theAccountChargedElseThePartners(level);
    }

    /** Road 16's shape: the account the tier is charged on when that account is funded here, else the partner's balance. */
    private String theAccountChargedElseThePartners(LevelAdmission level) {
        String partner = keyOf(level.getDbName(), level.getPartnerId());
        if (level.getChargeAccountId() == null) return partner;
        String account = partner + "@" + level.getChargeAccountId();
        return balances.containsKey(account) ? account : partner;
    }

    /** The switch ledger's rule: the account the rating step named, held in the tier — else refused, in the switch ledger's words. */
    private String theAccountTheTierNamed(LevelAdmission level) {
        Long id = level.getPackageAccountId();
        if (id == null) {
            throw new LedgerRefusal(NO_ACCOUNT, "tier " + level.getLevelIndex() + " (" + level.getDbName() + ") partner " + level.getPartnerId()
                + " names no package account: the rating step chose none");
        }
        String account = accountKey(level.getDbName(), id);
        if (!balances.containsKey(account)) {
            throw new LedgerRefusal(ACCOUNT_NOT_FOUND, "account " + id + " of tier " + level.getLevelIndex() + " is not held in " + level.getDbName());
        }
        return account;
    }

    /** A funded account answers its own id; a partner's balance answers a stable made-up one. */
    private static Long accountOf(String key) {
        int at = key.indexOf('@');
        return at >= 0 ? Long.parseLong(key.substring(at + 1)) : (long) Math.abs(key.hashCode() % 100_000);
    }
}
