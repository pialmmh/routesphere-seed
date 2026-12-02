package com.telcobright.seed.sessionflow.internal;

import com.telcobright.seed.sessionflow.api.CdrEvent;
import com.telcobright.seed.sessionflow.api.TierSettlement;
import com.telcobright.seed.sessionflow.spi.LeftoverSettlement;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * I349 · The records of a session a stopped process left in the air, stamped from what the ledger settled for each tier (routesphere main
 * {@code docs/architecture/seed-leftover-record-from-the-row-i349.md} §2). The record was made at the hand-over and knows the FIRST window
 * only; the money followed the row. So:
 * <ul>
 *   <li>a CLOSED tier's record takes the row's charge (in money or in units, by the journal line's unit) and the settlement's balance after;</li>
 *   <li>a tier NOT closed keeps the line's amounts and its meta says {@code settle} = OWED, as a live record says it;</li>
 *   <li>a number equal BY VALUE is never rewritten (a session of one window stays today's record byte for byte); the meta is spliced;</li>
 *   <li>a record without a settlement (a tier never journaled: a zero rate, a lane that charges at once) is not touched, without a word.</li>
 * </ul>
 * Which record a settlement belongs to = its line's tier database = the record's {@code tenant}, never the position in a list. A reserve of
 * ANOTHER account than the record names is not stamped (a tier that rotated, §5.5). Pure: answers the WARN lines, the caller says them.
 */
public final class LeftoverStamp {

    private LeftoverStamp() {}

    public static List<String> stamp(List<CdrEvent> tiers, List<LeftoverSettlement> settled, Predicate<String> paysInMoney) {
        List<String> warnings = new ArrayList<>();
        for (LeftoverSettlement settlement : settled) {
            CdrEvent record = recordOf(tiers, settlement, warnings);
            if (record == null || !sameAccount(record, settlement, warnings)) continue;
            if (settlement.closed()) takeTheRow(record, settlement.settlement(), paysInMoney.test(settlement.line().uom()));
            else record.additionalMetaData = CdrJson.withTopLevelWord(record.additionalMetaData, "settle", "OWED");
        }
        return warnings;
    }

    private static CdrEvent recordOf(List<CdrEvent> tiers, LeftoverSettlement settlement, List<String> warnings) {
        String tenant = settlement.line().tenant();
        List<CdrEvent> mine = tiers.stream().filter(r -> tenant != null && tenant.equals(r.tenant)).toList();
        if (mine.size() == 1) return mine.get(0);
        warnings.add(mine.isEmpty()
            ? "the settlement of tier " + tenant + " (" + settlement.line().reference() + ") has no record of that tier: nothing stamped"
            : "the settlement of tier " + tenant + " (" + settlement.line().reference() + ") matches " + mine.size() + " records: nothing stamped");
        return null;
    }

    /** §5.5 · both accounts typed and set and different = the record names another account than the row: not stamped, one WARN. */
    private static boolean sameAccount(CdrEvent record, LeftoverSettlement settlement, List<String> warnings) {
        Long reserved = settlement.line().account(), named = record.idPackageAccount;
        if (reserved == null || named == null || reserved.equals(named)) return true;
        warnings.add("tier " + record.tenant + ": the reserve " + settlement.line().reference() + " is of account " + reserved
            + " but the record names account " + named + ": not stamped (a tier that changed its account)");
        return false;
    }

    private static void takeTheRow(CdrEvent record, TierSettlement row, boolean inMoney) {
        BigDecimal charged = row.charged();
        if (charged != null && inMoney && !sameValue(record.inPartnerCost, charged)) record.inPartnerCost = charged;
        if (charged != null && !inMoney && !sameValue(record.packageAmount, charged)) record.packageAmount = charged;
        if (row.balanceAfter() != null) record.additionalMetaData = CdrJson.withTopLevelNumber(record.additionalMetaData, "balanceAfter", row.balanceAfter());
    }

    private static boolean sameValue(BigDecimal a, BigDecimal b) {
        return a != null && a.compareTo(b) == 0;
    }
}
