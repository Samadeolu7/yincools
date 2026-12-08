package com.java.yincools.domain.model;

public enum EntryType {
    CHARGE,
    PAYMENT,
    PARTS_COST,
    SHOP_EXPENSE,
    /**
     * Parts bought from a supplier -- increases what we owe them. Keyed by
     * (supplierId, quoteId): the net is the cost of that quote's lines
     * bought from that supplier. Deliberately NOT counted in profit (that's
     * PARTS_COST on the job) -- this is the payables side of the same money.
     */
    SUPPLIER_PURCHASE,
    /** Money paid to a supplier -- keyed by (supplierId, date): the net is the total paid them that day. */
    SUPPLIER_PAYMENT
}
