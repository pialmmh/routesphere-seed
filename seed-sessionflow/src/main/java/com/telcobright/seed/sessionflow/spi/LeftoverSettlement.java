package com.telcobright.seed.sessionflow.spi;

import com.telcobright.seed.sessionflow.api.TierSettlement;

/**
 * I349 · What the ledger answered for ONE tier of a session a stopped process left in the air: the tier's first journal line (its reference,
 * tier database, account and unit) and the settlement {@code settleAsHeld} gave back. {@code settlement} null = the ledger refused or did not
 * answer. Closed = the tier's row was there and is charged; anything else is OWED.
 */
public record LeftoverSettlement(SessionJournal.Held line, TierSettlement settlement) {

    public boolean closed() {
        return settlement != null && settlement.closed();
    }
}
