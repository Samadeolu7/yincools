package com.java.yincools.web;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AmountsTest {

    @Test
    void readsTheWaysAmountsGetTyped() {
        assertThat(Amounts.parse("12000")).isEqualByComparingTo("12000");
        assertThat(Amounts.parse("12,000")).isEqualByComparingTo("12000");
        assertThat(Amounts.parse(" N12,000 ")).isEqualByComparingTo("12000");
        assertThat(Amounts.parse("NGN 12 000")).isEqualByComparingTo("12000");
        assertThat(Amounts.parse("₦12,000")).isEqualByComparingTo("12000");
        assertThat(Amounts.parse("20k")).isEqualByComparingTo("20000");
        assertThat(Amounts.parse("1.5m")).isEqualByComparingTo("1500000");
        assertThat(Amounts.parse("2500.50")).isEqualByComparingTo("2500.50");
        assertThat(Amounts.parse("0")).isEqualByComparingTo("0");
    }

    @Test
    void blankMeansNotAnswered() {
        assertThat(Amounts.parse(null)).isNull();
        assertThat(Amounts.parse("   ")).isNull();
    }

    @Test
    void refusesInsteadOfGuessing() {
        // Before: "-500" saved 500, "abc" wiped the answer, "20k" saved 20.
        for (String bad : new String[] {"-500", "abc", "12,0o0", "12000 15000", "1.2.3", "20kg"}) {
            assertThatThrownBy(() -> Amounts.parse(bad)).as(bad).isInstanceOf(Amounts.BadAmount.class);
        }
    }

    @Test
    void aLoneValueWithACommaIsNotSplitIntoTwo() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addParameter("cost", "12,000");
        request.addParameter("supplier", "Ade, Sons & Co");

        assertThat(Amounts.values(request, "cost")).containsExactly("12,000");
        assertThat(Amounts.values(request, "supplier")).containsExactly("Ade, Sons & Co");
        assertThat(Amounts.values(request, "missing")).isEmpty();
    }
}
