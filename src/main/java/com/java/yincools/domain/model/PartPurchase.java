package com.java.yincools.domain.model;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * One part actually bought for a job -- the day's "list of everything
 * bought", filled in on the end-of-day close (DayCloseService). Either one of
 * the job's quoted lines (quoteItemId set) or an extra part he typed in
 * himself (quoteItemId null -- "miscellaneous").
 *
 * This is the detail, not the money fact: the ledger is kept in step by
 * DayCloseService -- the job's PARTS_COST is the sum of its purchases, and
 * what we owe a supplier for a day (SUPPLIER_PURCHASE) is the sum of that
 * day's purchases from them. Editable/removable for that reason: correcting
 * a row here re-states those totals, and the ledger records the delta.
 */
@Entity
@Getter
@Setter
@NoArgsConstructor
public class PartPurchase {

    @Id
    @GeneratedValue
    private Long id;

    private Long jobId;

    /** The quote line this purchase answers; null for an extra (miscellaneous) part. */
    private Long quoteItemId;

    /** Snapshot of the part name -- survives the quote line being edited away. */
    private String partName;

    private BigDecimal cost;

    /** Null = no supplier (own stock, paid cash somewhere one-off). */
    private Long supplierId;

    /** The day it was bought -- the day being closed. */
    private LocalDate date;
}
