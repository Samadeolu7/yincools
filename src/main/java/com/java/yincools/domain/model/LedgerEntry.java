package com.java.yincools.domain.model;

import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;

/**
 * Append-only. No row in this table is ever updated or deleted after insert --
 * see LedgerRepository, which does not expose update/delete methods at all.
 * A correction is just another row whose signedAmount is the delta needed to
 * bring the net for (jobId, type) to the newly stated total.
 */
@Entity
@Getter
@Setter
@NoArgsConstructor
public class LedgerEntry {

    @Id
    @GeneratedValue
    private Long id;

    @Enumerated(EnumType.STRING)
    private EntryType type;

    private BigDecimal signedAmount;

    /** Null for SHOP_EXPENSE, and for costs shared across a visit rather than tied to one job. */
    private Long jobId;

    /** Null wherever jobId is null, for the same reason. */
    private Long vehicleId;

    /** Null for SHOP_EXPENSE only. */
    private Long customerId;

    private LocalDate date;

    private String note;

    /**
     * Which supplier a PARTS_COST entry came from, when it's the one regular
     * supplier extending credit -- null everywhere else, including most
     * PARTS_COST entries (most parts aren't from that supplier). Purely
     * informational: feeds the /suppliers/credit report so what Dad agreed
     * to pay can be checked against what the supplier's own tally says
     * later, never anything the ledger math itself depends on.
     */
    private String partsSupplier;

    /** Set only on SUPPLIER_PURCHASE / SUPPLIER_PAYMENT rows. */
    private Long supplierId;

    /** Set only on SUPPLIER_PURCHASE rows -- which quote's parts were bought. */
    private Long quoteId;

    private boolean correction;

    private Instant createdAt;
}
