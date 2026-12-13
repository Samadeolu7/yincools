package com.java.yincools.domain.model;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * One part/charge line on a Quote -- "Compressor: NGN 5,000", or "Gas × 2:
 * NGN 30,000" (amount is the line total, quantity × price each). A quote's
 * total is always the sum of its items, never stored separately, so there's
 * nothing to keep in sync. Immutable once created, same as the Quote it
 * belongs to.
 */
@Entity
@Getter
@Setter
@NoArgsConstructor
public class QuoteItem {

    @Id
    @GeneratedValue
    private Long id;

    private Long quoteId;

    private String partName;

    /** The line total -- quantity × price each. What the quote adds up. */
    private BigDecimal amount;

    /** How many. Null on lines from before quantities existed, which were one. */
    private BigDecimal quantity;

    /** The quantity, with the old null read as one. */
    public BigDecimal getQty() {
        return quantity == null || quantity.signum() <= 0 ? BigDecimal.ONE : quantity.stripTrailingZeros();
    }

    /** Price for one, worked back from the line total. */
    public BigDecimal getPriceEach() {
        return amount == null ? null : amount.divide(getQty(), 2, RoundingMode.HALF_UP);
    }

    /** "2" for whole numbers, "1.5" otherwise -- for showing next to the part name. */
    public String getQtyText() {
        return getQty().toPlainString();
    }
}
