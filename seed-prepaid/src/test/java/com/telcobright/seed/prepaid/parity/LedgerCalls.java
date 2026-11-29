package com.telcobright.seed.prepaid.parity;

import com.telcobright.memledger.api.MemLedger;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * I310 · What the switch ledger asks of its MemLedger, counted — on a ledger over the wire each is a round trip: a row by its key is one, a
 * whole table is one (two streams' worth). And the rows it refuses, as a recall-db refuses a row IN DOUBT: that row by its key, and every
 * list of its table.
 */
public final class LedgerCalls {

    private final AtomicInteger rows = new AtomicInteger(), lists = new AtomicInteger();
    /** "<entity>#<id>" of the rows in doubt. */
    private final Set<String> inDoubt = ConcurrentHashMap.newKeySet();

    /** Rows read by their keys since the last {@link #reset}. */
    public int rowReads() { return rows.get(); }

    /** Whole tables read since the last {@link #reset}. */
    public int lists() { return lists.get(); }

    /** Every call the ledger was asked since the last {@link #reset}: rows by key and whole tables together — the ONE number of the judging row. */
    public int all() { return rowReads() + lists(); }

    public void reset() {
        rows.set(0);
        lists.set(0);
    }

    public void putInDoubt(String entity, long id) { inDoubt.add(entity + "#" + id); }

    MemLedger counting(MemLedger real) {
        return (MemLedger) Proxy.newProxyInstance(LedgerCalls.class.getClassLoader(), new Class<?>[] {MemLedger.class}, (proxy, method, args) -> {
            if (method.getName().equals("getEntity") && args.length == 3) aRow((String) args[1], args[2]);
            if (method.getName().equals("getAllEntities")) aTable((String) args[1]);
            try {
                return method.invoke(real, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }

    private void aRow(String entity, Object id) {
        rows.incrementAndGet();
        if (inDoubt.contains(entity + "#" + id)) throw new IllegalStateException(entity + " id=" + id + ": outcome of txn T unknown — retry after it settles");
    }

    private void aTable(String entity) {
        lists.incrementAndGet();
        if (inDoubt.stream().anyMatch(row -> row.startsWith(entity + "#"))) throw new IllegalStateException("a row of " + entity + " is in doubt: the list is not answered while it is");
    }
}
