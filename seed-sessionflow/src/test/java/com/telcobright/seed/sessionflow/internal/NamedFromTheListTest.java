package com.telcobright.seed.sessionflow.internal;

import com.telcobright.rtc.domainmodel.LevelAdmission;
import com.telcobright.rtc.domainmodel.PartnerType;
import com.telcobright.rtc.domainmodel.mysqlentity.PackageAccount;
import com.telcobright.rtc.domainmodel.mysqlentity.Partner;
import com.telcobright.rtc.domainmodel.nonentity.Tenant;
import com.telcobright.seed.sessionflow.api.TierSettlement;
import com.telcobright.seed.sessionflow.spi.LedgerPort;
import com.telcobright.seed.sessionflow.testkit.InMemoryLedger;
import com.telcobright.seed.sessionflow.testkit.TenantTreeBuilder;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * I310 · {@link LedgerPort}'s default {@code accountsNamed} — the buyer's whole list, filtered — says once per class that it read such a list;
 * the ledger of many roots asks the root's own ledger for the NAMED accounts, never for its list.
 */
class NamedFromTheListTest {

    @Test
    void theDefault_filtersTheBuyersList_inTheIdsOrder_eachOnce_andSaysSoOnce() {
        ForgetfulWrapper ledger = new ForgetfulWrapper();

        assertThat(ids(ledger.accountsNamed(buyerOf("btcl"), Arrays.asList(3L, null, 1L, 3L, 9L)))).containsExactly(3L, 1L);
        ledger.accountsNamed(buyerOf("btcl"), List.of(1L));
        ledger.accountsNamed(buyerOf("btcl"), List.of(2L));

        assertThat(NamedFromTheList.linesFor(ForgetfulWrapper.class)).as("one WARN for three asks").isEqualTo(1);
    }

    @Test
    void aLedgerThatCachesNoPurchases_answersNothing_andStaysQuiet() {
        assertThat(new InMemoryLedger().accountsNamed(buyerOf("btcl"), List.of(1L))).isEmpty();
        assertThat(NamedFromTheList.linesFor(InMemoryLedger.class)).isZero();
    }

    @Test
    void theLedgerOfManyRoots_asksTheTiersOwnRoot_forTheNamedAccounts_neverForAList() {
        List<String> asked = new CopyOnWriteArrayList<>();
        PerRootLedger ledgers = new PerRootLedger(PerRootLedger::rootByTheChain);
        ledgers.add("btcl", new Reading("btcl", asked));
        ledgers.add("ccl", new Reading("ccl", asked));

        assertThat(ids(ledgers.accountsNamed(buyerOf("ccl"), List.of(7L, 5L)))).containsExactly(7L, 5L);

        assertThat(asked).as("that root's ledger, by the ids, once").containsExactly("ccl named [7, 5]");
        assertThat(NamedFromTheList.linesFor(PerRootLedger.class)).isZero();
    }

    /** A ledger that lists the buyer's accounts and forgot to pass the named road on. */
    static final class ForgetfulWrapper extends Silent {
        @Override public Optional<List<PackageAccount>> accountsOf(LevelAdmission buyer) { return Optional.of(List.of(account(1), account(2), account(3))); }
    }

    /** A root's ledger that reads named accounts by their keys. */
    static final class Reading extends Silent {
        private final String root;
        private final List<String> asked;
        Reading(String root, List<String> asked) { this.root = root; this.asked = asked; }
        @Override public Optional<List<PackageAccount>> accountsOf(LevelAdmission buyer) { asked.add(root + " LIST"); return Optional.of(List.of()); }
        @Override public Optional<List<PackageAccount>> accountsNamed(LevelAdmission buyer, List<Long> ids) {
            asked.add(root + " named " + ids);
            return Optional.of(ids.stream().map(id -> account(id)).toList());
        }
    }

    private abstract static class Silent implements LedgerPort {
        @Override public Optional<Reservation> reserve(LevelAdmission level, BigDecimal amount, String reference) { return Optional.empty(); }
        @Override public TierSettlement settle(LevelAdmission level, BigDecimal charged) { return null; }
        @Override public void release(LevelAdmission level, String why) { }
    }

    private static PackageAccount account(long id) {
        PackageAccount account = new PackageAccount();
        account.setId(id);
        return account;
    }

    private static List<Long> ids(Optional<List<PackageAccount>> accounts) { return accounts.orElseThrow().stream().map(PackageAccount::getId).toList(); }

    private static LevelAdmission buyerOf(String root) {
        Tenant tenant = new TenantTreeBuilder().root(root).partner(1, "client", PartnerType.CUSTOMER).and().build();
        Partner partner = new Partner();
        partner.setIdPartner(1);
        partner.setPartnerName("client");
        return new LevelAdmission(0, tenant, partner, null);
    }
}
