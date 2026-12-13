package com.java.yincools.domain.model;

import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDate;

/**
 * Deliberately NOT a LedgerEntry source -- a quote is a proposal, not a
 * financial fact, and the ledger only ever records real facts. This entity
 * lives entirely outside the ledger until (if) it's accepted and converted.
 *
 * The quoted total is never stored here -- it's always the sum of this
 * quote's QuoteItem rows (see QuoteService.totalFor()), so there's nothing
 * to keep in sync as items are added.
 */
@Entity
@Getter
@Setter
@NoArgsConstructor
public class Quote {

    @Id
    @GeneratedValue
    private Long id;

    /** Nullable -- a quote can exist before a Customer does. */
    private Long customerId;

    /** Set when there's a persisted Vehicle behind this quote. */
    private Long vehicleId;

    /** Free text fallback, same pattern as Job.vehicleNote. */
    private String vehicleNote;

    @Enumerated(EnumType.STRING)
    private WorkType workType;

    private LocalDate date;

    /** Free text (e.g. "120,000 km") shown on the quote document. */
    private String mileage;

    /** Null until accepted; set by "Convert to Job". */
    private Long convertedToJobId;

    /**
     * The price actually agreed with the customer when they went ahead --
     * often negotiated down from the quoted total. Becomes the job's charge.
     * Null when converted without a stated price (charged the quote total).
     */
    private java.math.BigDecimal agreedPrice;

    /** Set when Dad says on the end-of-day close that this customer didn't go ahead. */
    private LocalDate declinedOn;

    /**
     * Client-generated UUID from the offline quote-capture flow -- same
     * idempotency purpose as Job.clientId: lets a retried submission (phone
     * lost signal before the first response arrived) be recognized as
     * already-processed instead of creating a duplicate quote. Null for
     * quotes created through the normal form.
     */
    private String clientId;
}
