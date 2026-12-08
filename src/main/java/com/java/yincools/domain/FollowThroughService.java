package com.java.yincools.domain;

import com.java.yincools.domain.model.Job;
import com.java.yincools.domain.model.Quote;
import com.java.yincools.persistence.JobRepository;
import com.java.yincools.persistence.QuoteItemRepository;
import com.java.yincools.persistence.QuoteRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * Read-only: of the quotes Dad sent in a date range, who went ahead (the
 * quote became a job) and how much they've actually paid. Purely a view
 * over Quote.convertedToJobId and the job's ledger-backed cache -- nothing
 * new is stored.
 */
@Service
@RequiredArgsConstructor
public class FollowThroughService {

    private final QuoteRepository quoteRepo;
    private final QuoteItemRepository quoteItemRepo;
    private final JobRepository jobRepo;

    public enum Status {
        WAITING("No answer yet"),
        NOT_TAKEN("Didn't go ahead"),
        UNPAID("Went ahead — not paid"),
        PART_PAID("Went ahead — part paid"),
        PAID("Went ahead — paid");

        private final String label;

        Status(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /** charged/paid/balance are null when the quote never became a job. */
    public record Row(Quote quote, BigDecimal quoted, Status status, BigDecimal charged, BigDecimal paid, BigDecimal balance) {
    }

    public record Report(LocalDate from, LocalDate to, List<Row> rows) {
        public long quoteCount() {
            return rows.size();
        }

        public long wentAhead() {
            return rows.stream().filter(r -> r.status() != Status.NOT_TAKEN && r.status() != Status.WAITING).count();
        }

        /** Whole-number percentage of quotes that became jobs. */
        public long wentAheadPercent() {
            return rows.isEmpty() ? 0 : Math.round(100.0 * wentAhead() / rows.size());
        }

        public BigDecimal totalQuoted() {
            return sum(rows.stream().map(Row::quoted).toList());
        }

        public BigDecimal quotedButNotTaken() {
            return sum(rows.stream().filter(r -> r.status() == Status.NOT_TAKEN).map(Row::quoted).toList());
        }

        public BigDecimal stillWaiting() {
            return sum(rows.stream().filter(r -> r.status() == Status.WAITING).map(Row::quoted).toList());
        }

        public BigDecimal totalCharged() {
            return sum(rows.stream().map(Row::charged).toList());
        }

        public BigDecimal totalPaid() {
            return sum(rows.stream().map(Row::paid).toList());
        }

        public BigDecimal totalOutstanding() {
            return sum(rows.stream().map(Row::balance).filter(b -> b != null && b.signum() > 0).toList());
        }

        public long count(Status status) {
            return rows.stream().filter(r -> r.status() == status).count();
        }

        private static BigDecimal sum(List<BigDecimal> values) {
            return values.stream().filter(v -> v != null).reduce(BigDecimal.ZERO, BigDecimal::add);
        }
    }

    public Report report(LocalDate from, LocalDate to) {
        List<Row> rows = quoteRepo.findByDateBetweenOrderByDateDescIdDesc(from, to).stream()
                .map(this::toRow)
                .toList();
        return new Report(from, to, rows);
    }

    private Row toRow(Quote quote) {
        BigDecimal quoted = quoteItemRepo.findByQuoteId(quote.getId()).stream()
                .map(i -> i.getAmount())
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        Job job = quote.getConvertedToJobId() == null ? null : jobRepo.findById(quote.getConvertedToJobId()).orElse(null);
        if (job == null) {
            return new Row(quote, quoted, quote.getDeclinedOn() != null ? Status.NOT_TAKEN : Status.WAITING, null, null, null);
        }
        BigDecimal charged = zeroIfNull(job.getCachedCharge());
        BigDecimal paid = zeroIfNull(job.getCachedPaid());
        BigDecimal balance = zeroIfNull(job.getCachedBalance());
        Status status;
        if (charged.signum() == 0 && paid.signum() == 0) {
            // Voided job -- treat as not going ahead rather than "paid in full of nothing".
            status = Status.NOT_TAKEN;
        } else if (balance.signum() <= 0) {
            status = Status.PAID;
        } else if (paid.signum() > 0) {
            status = Status.PART_PAID;
        } else {
            status = Status.UNPAID;
        }
        return new Row(quote, quoted, status, charged, paid, balance);
    }

    private static BigDecimal zeroIfNull(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
