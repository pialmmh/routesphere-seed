package com.telcobright.seed.sessionflow.internal;

import com.telcobright.rtc.domainmodel.LevelAdmission;
import com.telcobright.rtc.domainmodel.mysqlentity.PackageAccount;
import com.telcobright.seed.sessionflow.spi.LedgerPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * I310 · The accounts a lane named, taken OUT OF A LIST by their ids — and {@link LedgerPort}'s default {@code accountsNamed} made of it: the
 * buyer's whole list, filtered. The answer is right; its cost is the buyer's history (two reads per account the buyer ever had, on a ledger
 * over the wire), which is what a lane that names its accounts is free of. So a ledger that keeps the default and reads such a list says so
 * ONCE per class, at WARN. A ledger that caches no purchases answers nothing here and stays quiet (the tree's accounts are in memory).
 */
public final class NamedFromTheList {

    private static final Logger log = LoggerFactory.getLogger(LedgerPort.class);
    /** The lines written per ledger class (a row's view: 0 or 1). */
    private static final Map<String, Integer> LINES = new ConcurrentHashMap<>();

    private NamedFromTheList() {}

    /** The SPI's default answer: the buyer's list, filtered; empty = this ledger caches no purchases. */
    public static Optional<List<PackageAccount>> of(LedgerPort ledger, LevelAdmission buyer, List<Long> accountIds) {
        Optional<List<PackageAccount>> list = ledger.accountsOf(buyer);
        if (list.isPresent()) sayItOnce(ledger.getClass().getName());
        return list.map(accounts -> inOrder(accounts, accountIds));
    }

    /** The accounts of {@code list} with these ids, as the list's own objects: in the ids' order, each once; a null id and one the list lacks are left out. */
    public static List<PackageAccount> inOrder(List<PackageAccount> list, List<Long> accountIds) {
        Map<Long, PackageAccount> byId = new HashMap<>();
        for (PackageAccount account : list) if (account != null && account.getId() != null) byId.putIfAbsent(account.getId(), account);
        List<PackageAccount> named = new ArrayList<>(accountIds.size());
        for (Long id : eachOnce(accountIds)) if (byId.containsKey(id)) named.add(byId.get(id));
        return List.copyOf(named);
    }

    /** The ids in their order, each once, no null. */
    public static Set<Long> eachOnce(List<Long> accountIds) {
        Set<Long> ids = new LinkedHashSet<>(accountIds);
        ids.remove(null);
        return ids;
    }

    /** How many lines were written for {@code ledger}'s class. */
    public static int linesFor(Class<?> ledger) { return LINES.getOrDefault(ledger.getName(), 0); }

    private static void sayItOnce(String ledger) {
        if (LINES.putIfAbsent(ledger, 1) != null) return;
        log.warn("{} keeps LedgerPort's default accountsNamed: an account a lane NAMES is looked for in the buyer's WHOLE list — I310 is OFF on it (a tap's"
            + " ledger reads grow with the payer's history). A ledger that wraps another passes the road on; one that holds the rows reads them by"
            + " their keys. Said once for this class.", ledger);
    }
}
