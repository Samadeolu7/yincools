package com.java.yincools.domain.model;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;

/**
 * One part/charge line on a Quote -- "Compressor: NGN 5,000". A quote's
 * total is always the sum of its items, never stored separately, so there's
 * nothing to keep in sync.
 *
 * actualCost/supplier are the other side of the same line: what Dad really
 * paid for that part, and who he bought it from. Asked once at the end of
 * the day on the Today's Costs screen (CostCheckService), since he usually
 * only knows them after he's been to the market -- never at quote time.
 * These per-line answers are the detail; the money facts they imply (what
 * we owe each supplier, the job's parts cost once converted) are pushed to
 * the ledger by CostCheckService.syncQuote. Null actualCost means "not
 * answered yet"; zero is a real answer (workmanship, nothing bought).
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

    private BigDecimal amount;

    /** What Dad actually paid for this part. Null until he answers the end-of-day cost check. */
    private BigDecimal actualCost;

    /** Who he bought it from (Supplier.id). Null for "no supplier" -- e.g. workmanship, or parts from his own stock. */
    private Long supplierId;
}
