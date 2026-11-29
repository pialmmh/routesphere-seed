package com.telcobright.seed.switchledger.internal;

import com.telcobright.rtc.domainmodel.LevelAdmission;
import com.telcobright.rtc.domainmodel.mysqlentity.PackageAccount;
import com.telcobright.seed.sessionflow.api.LogText;
import com.telcobright.seed.sessionflow.internal.NamedFromTheList;
import com.telcobright.seed.sessionflow.spi.LedgerPort.Bucket;
import com.telcobright.seed.sessionflow.spi.LedgerPort.Ids;
import com.telcobright.seed.sessionflow.spi.LedgerPort.LedgerFault;
import com.telcobright.seed.sessionflow.spi.LedgerPort.Offer;
import com.telcobright.seed.sessionflow.spi.LedgerPort.Purchase;
import com.telcobright.seed.sessionflow.spi.LedgerPort.Purchased;
import com.telcobright.seed.switchledger.api.ChargeReference;
import com.telcobright.seed.switchledger.api.LedgerPurchase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * L2b item 4 · Purchases THROUGH the ledger (design §5.3, decision 2) and the partner's accounts read from the ledger's cached purchases
 * (S4). A purchase is ONE unit: the purchase row, an account per bucket of the offer with its opening balance, and — where the ledger keeps
 * references ({@code packageaccountcharge}) — its reference row {@code purchase:<reference>} (its {@code id_packageaccount} = the PURCHASE's
 * id), so a repeated reference answers the first purchase even after a restart; without that table, the first answers are remembered in
 * memory (bounded). Ids come from the application's source above what the ledger holds today (one creator per table, S7) — and the
 * database gets those very ids (L2c): the ledger DB names the account's {@code @GeneratedValue} key as minted by the caller
 * ({@code LedgerDb.register}, mem-ledger's {@code keysMintedByTheCaller}), so every INSERT writes the id the account carries.
 *
 * <p>The partner → accounts index of a tier is made from the cache on its first ask (off the session's path: the admin roads, the first
 * admission of the tier), kept up to date by the purchases made here, and dropped when new rows were merged (a reload, a tier added) or an
 * account moved to another purchase. Its lists are never changed in place: a list is replaced by a longer one in one step, so a reader on
 * another admission's thread has the one or the other (I310). An account a lane NAMES is read by its key, without this index
 * ({@link #accountsNamed}).
 */
final class Purchases {

    private static final Logger log = LoggerFactory.getLogger(Purchases.class);
    private static final int KEPT = 100_000;
    static final String REFERENCE_UOM = "PURCHASE";

    private final Books books;
    private final Map<String, Purchased> answered = new LinkedHashMap<>(1024, 0.75f, false) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Purchased> eldest) { return size() > KEPT; }
    };
    /** tier → partner → its accounts' ids (made from the cache on the first ask, outside the map's lock: on the wire when the ledger is a server). */
    private final IndexPerTier<Map<Long, List<Long>>> accountsByPartner = new IndexPerTier<>();

    Purchases(Books books) { this.books = books; }

    /** ONE unit: the purchase, its accounts, its reference row; the same reference again → the first answer, nothing written. */
    synchronized Purchased purchase(LevelAdmission buyer, Offer offer, String reference, Ids ids) {
        refuseWithoutPurchases(buyer);
        String db = buyer.getDbName(), key = "purchase:" + reference;
        Purchased first = firstAnswer(db, key, reference);
        if (first != null) return new Purchased(first.purchaseId(), first.accounts(), true);
        UnitOfWork unit = books.unit();
        Purchased made = stage(unit, buyer, offer, key, ids);
        unit.commit("make purchase " + made.purchaseId() + " of partner " + buyer.getPartnerId() + " in " + db + " (" + reference + ")");
        answered.put(reference, made);
        indexTheNewAccounts(db, buyer.getPartnerId(), made.accounts());
        log.info("PURCHASE {} | partner {} of {}: purchase {} with accounts {} until {}", LogText.clean(reference), buyer.getPartnerId(), db, made.purchaseId(), made.accounts(), offer.expires());
        return made;
    }

    /**
     * The new accounts into their tier's kept partner index. None kept — none made yet, or one being made right now, which may have read
     * the purchases BEFORE this one committed (on the wire: two whole-table round trips) — the tier is forgotten: the next ask makes the
     * index from the ledger, which holds them now.
     */
    private void indexTheNewAccounts(String db, long partner, List<Long> accounts) {
        Map<Long, List<Long>> index = accountsByPartner.keptOrNull(db);
        if (index == null) {
            accountsByPartner.forget(db);
            return;
        }
        index.compute(partner, (p, held) -> withThoseItLacks(held, accounts));
    }

    /** The list and the accounts it lacks, as a NEW list (none lacked = the list itself). */
    private static List<Long> withThoseItLacks(List<Long> held, List<Long> accounts) {
        java.util.Set<Long> all = new java.util.LinkedHashSet<>(held == null ? List.of() : held);
        return all.addAll(accounts) || held == null ? List.copyOf(all) : held;
    }

    private Purchased stage(UnitOfWork unit, LevelAdmission buyer, Offer offer, String key, Ids ids) {
        String db = buyer.getDbName();
        long purchaseId = ids.next("packagepurchase", books.highestId(Books.PURCHASE));
        books.insertPurchase(unit, db, LedgerPurchase.made(purchaseId, offer.packageId(), buyer.getPartnerId(), offer.at(), offer.expires(), offer.price()));
        List<Long> accounts = new ArrayList<>();
        long highestAccount = books.highestId(Books.ACCOUNT);
        for (Bucket bucket : offer.buckets()) {
            long id = ids.next("packageaccount", Math.max(highestAccount, accounts.isEmpty() ? 0 : accounts.get(accounts.size() - 1)));
            books.openAccount(unit, db, id, purchaseId, offer.name() + "-" + bucket.uom(), bucket.uom(), bucket.opening() == null ? BigDecimal.ZERO : bucket.opening(), bucket.itemId());
            accounts.add(id);
        }
        if (books.keepsCharges()) {
            unit.insert(db, Books.CHARGE, key, new ChargeReference(key, purchaseId, REFERENCE_UOM, offer.price() == null ? BigDecimal.ZERO : offer.price(),
                BigDecimal.ZERO, BigDecimal.ZERO, null, books.now()));
        }
        return new Purchased(purchaseId, List.copyOf(accounts), false);
    }

    /** The first answer of this reference: remembered, or — after a restart — its reference row and the purchase's accounts in the cache. */
    private Purchased firstAnswer(String db, String key, String reference) {
        Purchased seen = answered.get(reference);
        if (seen != null || !books.keepsCharges()) return seen;
        ChargeReference row = books.ledger().getEntity(db, Books.CHARGE, key);
        if (row == null) return null;
        long purchaseId = row.getIdPackageAccount();
        List<Long> accounts = new ArrayList<>();
        for (PackageAccount a : books.ledger().<Long, PackageAccount>getAllEntities(db, Books.ACCOUNT).values()) {
            if (a.getIdpackagePurchase() != null && a.getIdpackagePurchase() == purchaseId) accounts.add(a.getId());
        }
        accounts.sort(Long::compare);
        return new Purchased(purchaseId, List.copyOf(accounts), false);
    }

    // ── S4 · the partner's accounts from the ledger's purchases ─────────────

    /**
     * The buyer's accounts at its tier, each a COPY with its purchase's expiry; empty = this ledger caches no purchases. L3 S6 — as
     * prime-context serves the catalog ({@code AllCacheLoader.buildPartnerAccountMap}): the accounts of ACTIVE purchases only (a cancelled
     * or suspended purchase never pays), in prime-context's order — the operator's priority ({@code onSelectPriority} > 0), then the
     * soonest expiry, then the older purchase, then the lower purchase id; an account's own id last. Expired purchases stay listed with
     * their expiry (the walk skips them, the officer sees them).
     */
    Optional<List<PackageAccount>> accountsOf(LevelAdmission buyer) {
        if (!books.keepsPurchases() || buyer.getDbName() == null) return Optional.empty();
        String db = buyer.getDbName();
        List<Long> ids = indexOf(db).getOrDefault((long) buyer.getPartnerId(), List.of());
        List<Held> held = new ArrayList<>(ids.size());
        for (Long id : ids) {
            Held one = heldWithItsPurchase(db, id);
            if (one != null && one.mayPay()) held.add(one);
        }
        held.sort(PRIME_CONTEXTS_ORDER);
        return Optional.of(held.stream().map(Held::account).toList());
    }

    /**
     * I310 · The buyer's accounts among the ids a lane NAMED, each a COPY with its purchase's expiry: the given order, each once, only those of
     * the buyer's own ACTIVE purchases. Two reads per id named, by key; the index is neither made nor asked, and no other account of the
     * buyer is read — so a payer's history, and a row in doubt elsewhere in the table, cost a named account nothing.
     */
    Optional<List<PackageAccount>> accountsNamed(LevelAdmission buyer, List<Long> accountIds) {
        if (!books.keepsPurchases() || buyer.getDbName() == null) return Optional.empty();
        List<PackageAccount> named = new ArrayList<>(accountIds.size());
        for (Long id : NamedFromTheList.eachOnce(accountIds)) {
            Held one = heldWithItsPurchase(buyer.getDbName(), id);
            if (one != null && one.mayPay() && one.isOf(buyer.getPartnerId())) named.add(one.account());
        }
        return Optional.of(List.copyOf(named));
    }

    /** An account as the ledger holds it now (a copy with its purchase's expiry) and its purchase; null = either is not held. */
    private Held heldWithItsPurchase(String db, long accountId) {
        PackageAccount live = books.liveAccount(db, accountId);
        LedgerPurchase purchase = live == null || live.getIdpackagePurchase() == null ? null : books.livePurchase(db, live.getIdpackagePurchase());
        return purchase == null ? null : new Held(withItsExpiry(live, purchase), purchase);
    }

    /** An account with its purchase. */
    private record Held(PackageAccount account, LedgerPurchase purchase) {
        /** A cancelled or suspended purchase never pays; an expired one is its reader's to skip. */
        boolean mayPay() { return "ACTIVE".equalsIgnoreCase(purchase.getStatus()); }

        boolean isOf(long partner) { return purchase.getIdPartner() != null && purchase.getIdPartner() == partner; }
    }

    /** prime-context's order of use ({@code AllCacheLoader.comparePurchases}), then the account's id. */
    private static final Comparator<Held> PRIME_CONTEXTS_ORDER = Comparator.<Held>comparingInt(h -> priorityOrLast(h.purchase()))
        .thenComparing(h -> h.purchase().getExpireDate(), Comparator.nullsLast(Comparator.naturalOrder()))
        .thenComparing(h -> h.purchase().getPurchaseDate(), Comparator.nullsLast(Comparator.naturalOrder()))
        .thenComparing(h -> h.purchase().getId(), Comparator.nullsLast(Comparator.naturalOrder()))
        .thenComparing(h -> h.account().getId(), Comparator.nullsLast(Comparator.naturalOrder()));

    /** A positive onSelectPriority is the operator's manual override; unset or not positive, the purchase sorts after every override. */
    private static int priorityOrLast(LedgerPurchase purchase) {
        Integer priority = purchase.getOnSelectPriority();
        return priority != null && priority > 0 ? priority : Integer.MAX_VALUE;
    }

    /** L3 · The buyer's purchases at its tier from the cache, oldest first (an officer's read, off the session's path); empty = none cached. */
    Optional<List<Purchase>> purchasesOf(LevelAdmission buyer) {
        if (!books.keepsPurchases() || buyer.getDbName() == null) return Optional.empty();
        long partner = buyer.getPartnerId();
        List<Purchase> purchases = new ArrayList<>();
        for (LedgerPurchase p : books.ledger().<Long, LedgerPurchase>getAllEntities(buyer.getDbName(), Books.PURCHASE).values()) {
            if (p.getIdPartner() != null && p.getIdPartner() == partner) purchases.add(purchaseOf(p));
        }
        purchases.sort(Comparator.comparingLong(Purchase::id));
        return Optional.of(List.copyOf(purchases));
    }

    private static Purchase purchaseOf(LedgerPurchase p) {
        return new Purchase(p.getId(), p.getIdPackage() == null ? 0 : p.getIdPackage(), p.getPurchaseDate(), p.getExpireDate(), p.getStatus(),
            p.getPrice(), p.getPriority() == null ? 0 : p.getPriority());
    }

    /** New rows merged, a tier added, an account moved: the index of every tier made again on its next ask. */
    void forgetTheIndex() { accountsByPartner.forget(); }

    /**
     * I266 · An account a lane named for {@code partner}: true when the cache holds it AND its purchase. When it is this partner's (its
     * purchase's partner) and the kept index lacks it — a purchase another client wrote after the index was made — it joins the index now.
     * The index is never MADE here (I310: on the wire that is two whole-table reads on an admission's thread): none kept = nothing to join,
     * and one being made is not kept ({@link #indexTheNewAccounts}). False = the account or its purchase is not held.
     */
    boolean heldFor(String db, long partner, long accountId) {
        Held one = heldWithItsPurchase(db, accountId);
        if (one != null && one.isOf(partner)) indexTheNewAccounts(db, partner, List.of(accountId));
        return one != null;
    }

    /** The tier's partner → accounts index; a read the ledger does not answer is a LedgerFault naming the tier and the table. */
    private Map<Long, List<Long>> indexOf(String db) { return accountsByPartner.of(db, this::indexFromTheCache); }

    /** Only the two reads are the ledger's (guarded); a slip in the making itself stays what it is (INTERNAL_ERROR, its stack logged). */
    private Map<Long, List<Long>> indexFromTheCache(String db) {
        Map<Long, Long> partnerOfPurchase = new HashMap<>();
        for (LedgerPurchase p : books.<Long, LedgerPurchase>rowsOf(db, Books.PURCHASE).values()) partnerOfPurchase.put(p.getId(), p.getIdPartner());
        Map<Long, List<Long>> index = new ConcurrentHashMap<>();
        for (PackageAccount a : books.<Long, PackageAccount>rowsOf(db, Books.ACCOUNT).values()) {
            Long partner = a.getIdpackagePurchase() == null ? null : partnerOfPurchase.get(a.getIdpackagePurchase());
            if (partner != null) index.computeIfAbsent(partner, p -> new ArrayList<>()).add(a.getId());
        }
        index.replaceAll((partner, list) -> list.stream().sorted().toList());          // never changed in place from here on
        return index;
    }

    private static PackageAccount withItsExpiry(PackageAccount live, LedgerPurchase purchase) {
        PackageAccount copy = RowFields.copyOf(live);                                   // C2b: every field, its class kept
        copy.setExpireDate(purchase == null ? null : purchase.getExpireDate());
        return copy;
    }

    private void refuseWithoutPurchases(LevelAdmission buyer) {
        if (!books.keepsPurchases()) {
            throw new LedgerFault("the ledger of " + buyer.getDbName() + " caches no purchases: name packagepurchase in its ledger DB (ledger.entities) to make purchases through it");
        }
    }
}
