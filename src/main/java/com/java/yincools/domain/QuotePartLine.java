package com.java.yincools.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * One row of a quote's itemized part/charge table -- "Compressor: NGN 5,000",
 * or "Gas × 2: NGN 30,000". amount is always the LINE TOTAL (quantity × price
 * each), so everything that adds a quote up stays a plain sum. quantity is
 * null or missing for one -- which is also what older offline-queued quotes
 * send, so they still read correctly.
 */
public record QuotePartLine(String partName, BigDecimal amount, BigDecimal quantity) {

    public QuotePartLine(String partName, BigDecimal amount) {
        this(partName, amount, null);
    }

    /** A line from a quantity and a price each. */
    public static QuotePartLine of(String partName, BigDecimal quantity, BigDecimal priceEach) {
        return new QuotePartLine(partName, priceEach.multiply(quantity).setScale(2, RoundingMode.HALF_UP), quantity);
    }

    /** The quantity to store: anything missing, zero or negative counts as one. */
    public BigDecimal quantityOrOne() {
        return quantity == null || quantity.signum() <= 0 ? BigDecimal.ONE : quantity.stripTrailingZeros();
    }
}
