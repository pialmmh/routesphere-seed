package com.telcobright.seed.sessionflow.internal;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * I349 §3 (R) · The meta of a leftover's record is SPLICED: ONE top-level value replaced or added, every other character kept. A map read and
 * written back would change digits nobody asked to change ({@code 100.000000} → {@code 100.0}; {@code 1.0E10} → {@code 1.0E+10}).
 */
class CdrJsonSpliceTest {

    /** Row 2's meta: six decimals, a double's exponent, a whole number, a nested key of the same name, the key's text inside a string. */
    static final String META = "{\"levelIndex\":0,\"balanceBefore\":100.000000,\"balanceAfter\":99.000000,\"cap\":1.0E10,\"whole\":7,"
        + "\"nested\":{\"balanceAfter\":5},\"note\":\"the text \\\"balanceAfter\\\":9 stays\",\"reserveRef\":\"h-1#0\"}";

    @Test
    void aValueEqualByValue_isNotRewritten_theMetaStaysByteForByte() {
        assertThat(CdrJson.withTopLevelNumber(META, "balanceAfter", new BigDecimal("99"))).isEqualTo(META);
        assertThat(CdrJson.withTopLevelNumber(META, "balanceAfter", new BigDecimal("99.00"))).isEqualTo(META);
    }

    @Test
    void anotherValue_changesTheOneTopLevelSpan_andNothingElse() {
        String stamped = CdrJson.withTopLevelNumber(META, "balanceAfter", new BigDecimal("97.00"));
        assertThat(stamped).isEqualTo(META.replace("\"balanceAfter\":99.000000,", "\"balanceAfter\":97.00,"));
        assertThat(stamped).contains("\"balanceBefore\":100.000000", "\"cap\":1.0E10", "\"whole\":7", "{\"balanceAfter\":5}",
            "\"the text \\\"balanceAfter\\\":9 stays\"");
    }

    @Test
    void theNumber_isWrittenPlain() {
        assertThat(CdrJson.withTopLevelNumber("{\"balanceAfter\":1}", "balanceAfter", new BigDecimal("1E+3"))).isEqualTo("{\"balanceAfter\":1000}");
    }

    @Test
    void anAbsentKey_isAddedLast_withACommaOnlyWhenTheObjectHasAField() {
        assertThat(CdrJson.withTopLevelNumber("{\"levelIndex\":0}", "balanceAfter", new BigDecimal("97.00"))).isEqualTo("{\"levelIndex\":0,\"balanceAfter\":97.00}");
        assertThat(CdrJson.withTopLevelNumber("{}", "balanceAfter", new BigDecimal("97.00"))).isEqualTo("{\"balanceAfter\":97.00}");
        assertThat(CdrJson.withTopLevelNumber(null, "balanceAfter", new BigDecimal("97.00"))).isEqualTo("{\"balanceAfter\":97.00}");
        assertThat(CdrJson.withTopLevelNumber("  ", "balanceAfter", new BigDecimal("97.00"))).isEqualTo("{\"balanceAfter\":97.00}");
    }

    @Test
    void aKeyOfTheSameNameInsideANestedObjectOrAString_isNotTheTopLevelKey() {
        assertThat(CdrJson.withTopLevelNumber("{\"nested\":{\"balanceAfter\":5}}", "balanceAfter", new BigDecimal("97")))
            .isEqualTo("{\"nested\":{\"balanceAfter\":5},\"balanceAfter\":97}");
        assertThat(CdrJson.withTopLevelNumber("{\"note\":\"\\\"balanceAfter\\\":9\"}", "balanceAfter", new BigDecimal("97")))
            .isEqualTo("{\"note\":\"\\\"balanceAfter\\\":9\",\"balanceAfter\":97}");
    }

    @Test
    void theSpacingOfTheMeta_isKept() {
        assertThat(CdrJson.withTopLevelNumber("{ \"balanceAfter\" : 99.0 , \"x\" : 1 }", "balanceAfter", new BigDecimal("97.00")))
            .isEqualTo("{ \"balanceAfter\" : 97.00 , \"x\" : 1 }");
    }

    @Test
    void aWord_isAddedOnlyWhenTheKeyIsAbsent() {
        assertThat(CdrJson.withTopLevelWord("{\"a\":1}", "settle", "OWED")).isEqualTo("{\"a\":1,\"settle\":\"OWED\"}");
        assertThat(CdrJson.withTopLevelWord("{\"settle\":\"OWED\"}", "settle", "OWED")).isEqualTo("{\"settle\":\"OWED\"}");
        assertThat(CdrJson.withTopLevelWord(null, "settle", "OWED")).isEqualTo("{\"settle\":\"OWED\"}");
    }

    @Test
    void aMetaThatIsNotOneObject_isAnsweredAsItIs() {
        assertThat(CdrJson.withTopLevelNumber("[1,2]", "balanceAfter", BigDecimal.ONE)).isEqualTo("[1,2]");
        assertThat(CdrJson.withTopLevelNumber("not json", "balanceAfter", BigDecimal.ONE)).isEqualTo("not json");
        assertThat(CdrJson.withTopLevelWord("{\"a\":1} {\"b\":2}", "settle", "OWED")).isEqualTo("{\"a\":1} {\"b\":2}");
    }
}
