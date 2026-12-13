package com.java.yincools.domain.model;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Someone Dad buys parts from. Created on first use (typing a new name on
 * the Today's Costs screen), same pattern as Vehicle -- there's no "add
 * supplier" admin screen to maintain. What we owe a supplier is never
 * stored here: it's always the sum of SUPPLIER_PURCHASE minus
 * SUPPLIER_PAYMENT ledger rows for this id (LedgerService.owedTo).
 */
@Entity
@Getter
@Setter
@NoArgsConstructor
public class Supplier {

    @Id
    @GeneratedValue
    private Long id;

    private String name;

    /** Optional -- for a one-tap WhatsApp/call from the supplier screen. */
    private String phone;
}
