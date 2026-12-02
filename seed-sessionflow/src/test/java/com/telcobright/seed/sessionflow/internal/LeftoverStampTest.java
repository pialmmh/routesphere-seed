package com.telcobright.seed.sessionflow.internal;

import com.telcobright.seed.sessionflow.api.CdrEvent;
import com.telcobright.seed.sessionflow.api.TierSettlement;
import com.telcobright.seed.sessionflow.spi.LeftoverSettlement;
import com.telcobright.seed.sessionflow.spi.SessionJournal;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * I349 §2 and §4 · The decision table, row by row, on the records a hand-over made: the record follows the row the ledger settled; a tier the
 * ledger did not close keeps the line's amounts and says OWED; equal numbers stay as they were; the tier is found by its database, never by
 * its position; another account than the record's is refused in words.
 */
class LeftoverStampTest {

    static final Predicate<String> BASES_RULE = uom -> uom == null || "BDT".equalsIgnoreCase(uom);   // RoutesphereFlow.paysInMoney's default

    static CdrEvent record(String tenant, Long account, String cost, String units, String meta) {
        CdrEvent cdr = new CdrEvent();
        cdr.tenant = tenant;
        cdr.idPackageAccount = account;
        cdr.inPartnerCost = cost == null ? null : new BigDecimal(cost);
        cdr.packageAmount = units == null ? null : new BigDecimal(units);
        cdr.additionalMetaData = meta;
        return cdr;
    }

    static SessionJournal.Held line(String tenant, Long account, String uom) {
        return new SessionJournal.Held(0, "btcl", tenant, 7, account, uom, BigDecimal.ONE, "h-1:" + tenant);
    }

    static LeftoverSettlement closed(SessionJournal.Held line, String charged, String after) {
        return new LeftoverSettlement(line, new TierSettlement(0, new BigDecimal(charged), new BigDecimal(charged), BigDecimal.ZERO,
            after == null ? null : new BigDecimal(after), true, null));
    }

    @Test
    void row1_manyWindows_theRecordTakesTheRowsCharge_andTheSettlementsBalance() {
        CdrEvent leaf = record("res_44_7", 3061L, "1", null, "{\"levelIndex\":0,\"balanceAfter\":399.00,\"reserveRef\":\"h-1:res_44_7\"}");
        List<String> warnings = LeftoverStamp.stamp(List.of(leaf), List.of(closed(line("res_44_7", 3061L, "BDT"), "300", "100.00")), BASES_RULE);
        assertThat(warnings).isEmpty();
        assertThat(leaf.inPartnerCost).isEqualByComparingTo("300");
        assertThat(leaf.additionalMetaData).isEqualTo("{\"levelIndex\":0,\"balanceAfter\":100.00,\"reserveRef\":\"h-1:res_44_7\"}");
    }

    @Test
    void row2_oneWindow_theRecordStaysTodaysRecordByteForByte() {
        String meta = "{\"levelIndex\":0,\"balanceAfter\":99.000000}";
        CdrEvent leaf = record("res_44_7", 3061L, "1.000000", null, meta);
        BigDecimal before = leaf.inPartnerCost;
        LeftoverStamp.stamp(List.of(leaf), List.of(closed(line("res_44_7", 3061L, "BDT"), "1", "99")), BASES_RULE);
        assertThat(leaf.inPartnerCost).isSameAs(before);
        assertThat(leaf.additionalMetaData).isSameAs(meta);
    }

    @Test
    void row3_aResellersTiers_eachRecordItsOwnRow_foundByTheDatabase_notByThePosition() {
        CdrEvent leaf = record("res_44", 9301L, "1", null, "{\"balanceAfter\":49}");
        CdrEvent root = record("btcl", 3044L, "1", null, "{\"balanceAfter\":79}");
        LeftoverStamp.stamp(List.of(leaf, root),
            List.of(closed(line("btcl", 3044L, "BDT"), "120", "-40"), closed(line("res_44", 9301L, "BDT"), "150", "-100")), BASES_RULE);
        assertThat(leaf.inPartnerCost).isEqualByComparingTo("150");
        assertThat(root.inPartnerCost).isEqualByComparingTo("120");
        assertThat(leaf.additionalMetaData).isEqualTo("{\"balanceAfter\":-100}");
        assertThat(root.additionalMetaData).isEqualTo("{\"balanceAfter\":-40}");
    }

    @Test
    void rows4and5_aTierTheLedgerDidNotClose_keepsTheLinesAmounts_andSaysOwed() {
        CdrEvent refused = record("res_44_7", 3061L, "1", null, "{\"balanceAfter\":99}");
        CdrEvent noRow = record("btcl", 3044L, "1", null, "{\"balanceAfter\":99}");
        LeftoverSettlement owedByTheRow = new LeftoverSettlement(line("btcl", 3044L, "BDT"),
            new TierSettlement(0, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, null, false, "no reserve row open under h-1:btcl"));
        LeftoverStamp.stamp(List.of(refused, noRow), List.of(new LeftoverSettlement(line("res_44_7", 3061L, "BDT"), null), owedByTheRow), BASES_RULE);
        assertThat(refused.inPartnerCost).isEqualByComparingTo("1");
        assertThat(noRow.inPartnerCost).isEqualByComparingTo("1");
        assertThat(refused.additionalMetaData).isEqualTo("{\"balanceAfter\":99,\"settle\":\"OWED\"}");
        assertThat(noRow.additionalMetaData).isEqualTo("{\"balanceAfter\":99,\"settle\":\"OWED\"}");
    }

    @Test
    void row6_paidInUnits_theUnitsTakeTheCharge_theMoneyIsNotTouched() {
        CdrEvent wifi = record("btcl", 1000000000007201L, "0.50", "1", "{\"balanceAfter\":59}");
        LeftoverStamp.stamp(List.of(wifi), List.of(closed(line("btcl", 1000000000007201L, "TF_min"), "300", "-240")), BASES_RULE);
        assertThat(wifi.packageAmount).isEqualByComparingTo("300");
        assertThat(wifi.inPartnerCost).isEqualByComparingTo("0.50");
    }

    @Test
    void row9_aRecordWithNoSettlement_isNotTouched_withoutAWord() {
        String meta = "{\"campaignId\":12}";
        CdrEvent view = record("btcl", 3044L, "0.40", null, meta);
        assertThat(LeftoverStamp.stamp(List.of(view), List.of(), BASES_RULE)).isEmpty();
        assertThat(view.inPartnerCost).isEqualByComparingTo("0.40");
        assertThat(view.additionalMetaData).isSameAs(meta);
    }

    @Test
    void row10_aReserveOfAnotherAccount_isNotStamped_oneWarnNamesBoth_andARecordNamingNoAccountIsStamped() {
        CdrEvent rotated = record("res_44_7", 3061L, "1", null, "{\"balanceAfter\":99}");
        List<String> warnings = LeftoverStamp.stamp(List.of(rotated), List.of(closed(line("res_44_7", 3062L, "BDT"), "300", "100")), BASES_RULE);
        assertThat(rotated.inPartnerCost).isEqualByComparingTo("1");
        assertThat(warnings).singleElement().satisfies(w -> assertThat(w).contains("3062").contains("3061"));

        CdrEvent named = record("res_44_7", null, "1", null, "{\"balanceAfter\":99}");
        assertThat(LeftoverStamp.stamp(List.of(named), List.of(closed(line("res_44_7", 3062L, "BDT"), "300", "100")), BASES_RULE)).isEmpty();
        assertThat(named.inPartnerCost).isEqualByComparingTo("300");
    }

    @Test
    void aSettlementOfATierThatHasNoRecord_isOneWarn_andNothingIsStamped() {
        CdrEvent leaf = record("res_44_7", 3061L, "1", null, "{\"balanceAfter\":99}");
        List<String> warnings = LeftoverStamp.stamp(List.of(leaf), List.of(closed(line("res_99", 77L, "BDT"), "300", "100")), BASES_RULE);
        assertThat(warnings).singleElement().satisfies(w -> assertThat(w).contains("res_99"));
        assertThat(leaf.inPartnerCost).isEqualByComparingTo("1");
    }
}
