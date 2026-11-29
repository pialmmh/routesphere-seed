package com.telcobright.seed.prepaid.parity;

import org.junit.jupiter.api.Test;

import static com.telcobright.seed.prepaid.parity.ParityScene.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * I324 · A renewal the ledger TOOK while its answer was lost, as a SESSION lives it: the call on its Prepaid, the REAL MemLedger, every
 * tier's renewal ONE record. The session hears a fault — it records nothing and goes on (a fault never cuts). Both tiers' windows are in
 * their rows and out of their accounts. The settlement gives them back, because it counts what each tier's ROW holds
 * ({@code seed-settle-from-the-open-row-i324.md} §3 rows 1 and 2; the port's rows 1, 3–6: seed-switch-ledger
 * {@code SettledFromTheOpenRowTest}).
 *
 * <pre>
 *   row 1  the session goes on: the next tick asks the SAME window again, the row holds one window more than the session believes —
 *          at the end every account is at (paid in − charged), no window lost
 *   row 2  the session ends right after the lost answer: the same
 * </pre>
 *
 * The plant: "the tier's total settles" ({@code SwitchUnit.heldByTheRow} answers the tier's own total) → both rows red, every account
 * one window short.
 */
class ARenewalAnsweredUnknownIsSettledByTheRowTest extends ParityRows {

    @Override protected ParityScene.Lane lane() { return ParityScene.Lane.ON_PREPAID; }

    @Test
    void row1_theSessionGoesOn_theSameWindowIsAskedAgain_everyAccountEndsAtPaidInLessCharged() {
        scene = open();
        CallContext call = scene.admitted("u1", PACKAGES_ONLY, DOMESTIC);                    // 1 held at the leaf (res_2#41: 99), 1 at the root (btcl#21: 9)
        scene.answer(call);
        scene.talk(58);

        theRenewalIsTakenAndItsAnswerLost(call);
        assertThat(scene.row("res_2", "u1#L0").getReserveUnit()).as("the ledger took the leaf's window").isEqualByComparingTo("2");
        assertThat(scene.row("btcl", "u1#L1").getReserveUnit()).as("and the root's, in the same record").isEqualByComparingTo("2");
        assertThat(call.levels).as("the session recorded nothing").allSatisfy(level -> assertThat(level.getTotalReserved()).isEqualByComparingTo("1"));
        assertThat(scene.balance("res_2", 41)).isEqualByComparingTo("98");
        assertThat(scene.balance("btcl", 21)).isEqualByComparingTo("8");

        scene.talk(60);
        assertThat(scene.renew(call)).as("the next tick asks the SAME window: the session's count did not move").isEqualTo(60.0);
        assertThat(scene.row("res_2", "u1#L0").getReserveUnit()).as("one window, held twice").isEqualByComparingTo("3");
        assertThat(call.levels).allSatisfy(level -> assertThat(level.getTotalReserved()).isEqualByComparingTo("2"));
        scene.talk(2);
        scene.hangUp(call);                                                                  // 120 s: two minutes at every tier

        assertThat(call.durationSec).isEqualTo(120.0);
        assertThat(call.settlements).hasSize(2).allSatisfy(settled -> {
            assertThat(settled.closed()).isTrue();
            assertThat(settled.charged()).isEqualByComparingTo("2");
            assertThat(settled.reserved()).as("what the row held").isEqualByComparingTo("3");
            assertThat(settled.returned()).as("the window of the lost answer").isEqualByComparingTo("1");
        });
        assertThat(scene.balance("res_2", 41)).as("100 paid in, 2 minutes used: 98 — the tier's total would leave 97").isEqualByComparingTo("98");
        assertThat(scene.balance("btcl", 21)).as("10 paid in, 2 used: 8 — the tier's total would leave 7").isEqualByComparingTo("8");
        assertThat(scene.rows("res_2")).isZero();
        assertThat(scene.rows("btcl")).isZero();
    }

    @Test
    void row2_theSessionEndsRightAfterTheLostAnswer_everyAccountEndsAtPaidInLessCharged() {
        scene = open();
        CallContext call = scene.admitted("u2", PACKAGES_ONLY, DOMESTIC);
        scene.answer(call);
        scene.talk(58);

        theRenewalIsTakenAndItsAnswerLost(call);
        scene.talk(2);
        scene.hangUp(call);                                                                  // 60 s: one minute at every tier

        assertThat(call.settlements).hasSize(2).allSatisfy(settled -> {
            assertThat(settled.charged()).isEqualByComparingTo("1");
            assertThat(settled.reserved()).as("the row held two, the session believed one").isEqualByComparingTo("2");
            assertThat(settled.returned()).isEqualByComparingTo("1");
        });
        assertThat(scene.balance("res_2", 41)).as("100 paid in, 1 minute used: 99 — the tier's total would leave 98").isEqualByComparingTo("99");
        assertThat(scene.balance("btcl", 21)).as("10 paid in, 1 used: 9 — the tier's total would leave 8").isEqualByComparingTo("9");
        assertThat(scene.rows("res_2")).isZero();
        assertThat(scene.rows("btcl")).isZero();
    }

    /** The renewal's ONE record is written by the ledger and no answer comes: the session hears a fault — the whole period, nothing recorded. */
    private void theRenewalIsTakenAndItsAnswerLost(CallContext call) {
        scene.calls.loseTheAnswerOfTheNextWrite();
        assertThat(scene.renew(call)).as("a fault never cuts a session: the whole period").isEqualTo(60.0);
        assertThat(scene.calls.answersLost()).as("the write reached the ledger").isEqualTo(1);
    }
}
