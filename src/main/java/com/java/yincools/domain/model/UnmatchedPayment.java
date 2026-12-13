package com.java.yincools.domain.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;

/**
 * Money that came in when Dad couldn't say who it was from (a bank alert in
 * someone else's name, a company paying) -- put aside from Telegram to be
 * sorted out later. Deliberately NOT a ledger entry: a PAYMENT belongs to a
 * job, and until we know which one, counting it as paid anywhere would make
 * a balance or the week's money-in wrong. Once matched it becomes an ordinary
 * PAYMENT on that job, dated the day the money came in.
 *
 * Open = not matched and not dismissed.
 */
@Entity
@Getter
@Setter
@NoArgsConstructor
public class UnmatchedPayment {

    @Id
    @GeneratedValue
    private Long id;

    private BigDecimal amount;

    /** The day the money came in -- the date the payment gets once matched. */
    private LocalDate receivedOn;

    /** What Dad typed, if anything ("20k from Mrs Ade") -- a clue for later. */
    @Column(length = 500)
    private String note;

    /** The Telegram message it was put aside from, so a double tap can't put it aside twice. */
    private Long sourceMessageId;

    private Instant createdAt;

    /** The job it turned out to be for. */
    private Long matchedJobId;

    /** Turned out not to be a customer payment. */
    private boolean dismissed;

    /** When it was matched or dismissed. */
    private LocalDate resolvedOn;

    public boolean isOpen() {
        return matchedJobId == null && !dismissed;
    }
}
