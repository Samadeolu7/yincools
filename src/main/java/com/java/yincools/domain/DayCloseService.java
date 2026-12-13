package com.java.yincools.domain;

import com.java.yincools.domain.model.DayClose;
import com.java.yincools.domain.model.Job;
import com.java.yincools.domain.model.PartPurchase;
import com.java.yincools.domain.model.Quote;
import com.java.yincools.domain.model.QuoteItem;
import com.java.yincools.domain.model.Supplier;
import com.java.yincools.persistence.DayCloseRepository;
import com.java.yincools.persistence.JobRepository;
import com.java.yincools.persistence.PartPurchaseRepository;
import com.java.yincools.persistence.QuoteItemRepository;
import com.java.yincools.persistence.QuoteRepository;
import com.java.yincools.persistence.UnmatchedPaymentRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The end-of-day close, in the order the day actually happened:
 *
 *  1. Who went ahead? Undecided quotes → yes (at the agreed price, which
 *     becomes the job's charge -- individual line prices don't matter here),
 *     no, or not yet.
 *  2. Which open jobs started? Accepted jobs not started yet → tick the ones
 *     that began.
 *  3. Parts for the jobs that started: each quoted part → what it actually
 *     cost and who it was bought from.
 *  4. Anything else bought: extra parts typed in (job, part, cost, supplier).
 *  5. Suppliers: what was bought from each today, what was paid them.
 *
 * Steps 3-4 write PartPurchase rows (the day's list of everything bought);
 * sync() then re-states the ledger from them -- each job's PARTS_COST, and
 * what we owe each supplier for the day (SUPPLIER_PURCHASE). Every write is
 * an "adjust to this total", so saving a step twice changes nothing.
 *
 * Asked from app.cost-check.start-hour (16:00) until app.cost-check.end-hour
 * (09:00) the next morning, Lagos time, until the day is marked finished.
 * After that it's quiet; an older day is reached from the close screen's
 * date picker.
 */
@Service
public class DayCloseService {

    /** How far back undecided quotes keep being offered in "who went ahead?". */
    static final int UNDECIDED_QUOTE_DAYS = 30;
    /** How far back accepted-but-not-started jobs keep being offered in "which started?". */
    static final int OPEN_JOB_DAYS = 60;

    private final QuoteRepository quoteRepo;
    private final QuoteItemRepository quoteItemRepo;
    private final JobRepository jobRepo;
    private final PartPurchaseRepository purchaseRepo;
    private final DayCloseRepository dayCloseRepo;
    private final QuoteService quoteService;
    private final JobService jobService;
    private final SupplierService supplierService;
    private final LedgerService ledgerService;
    private final UnmatchedPaymentRepository unmatchedRepo;
    private final int startHour;
    private final int endHour;
    private final ZoneId zone;
    private final Clock clock;

    @Autowired
    public DayCloseService(QuoteRepository quoteRepo, QuoteItemRepository quoteItemRepo, JobRepository jobRepo,
                           PartPurchaseRepository purchaseRepo, DayCloseRepository dayCloseRepo,
                           QuoteService quoteService, JobService jobService, SupplierService supplierService,
                           LedgerService ledgerService, UnmatchedPaymentRepository unmatchedRepo,
                           @Value("${app.cost-check.start-hour:16}") int startHour,
                           @Value("${app.cost-check.end-hour:9}") int endHour,
                           @Value("${app.zone:Africa/Lagos}") String zone) {
        this(quoteRepo, quoteItemRepo, jobRepo, purchaseRepo, dayCloseRepo, quoteService, jobService, supplierService,
                ledgerService, unmatchedRepo, startHour, endHour, ZoneId.of(zone), Clock.system(ZoneId.of(zone)));
    }

    DayCloseService(QuoteRepository quoteRepo, QuoteItemRepository quoteItemRepo, JobRepository jobRepo,
                    PartPurchaseRepository purchaseRepo, DayCloseRepository dayCloseRepo,
                    QuoteService quoteService, JobService jobService, SupplierService supplierService,
                    LedgerService ledgerService, UnmatchedPaymentRepository unmatchedRepo,
                    int startHour, int endHour, ZoneId zone, Clock clock) {
        this.quoteRepo = quoteRepo;
        this.quoteItemRepo = quoteItemRepo;
        this.jobRepo = jobRepo;
        this.purchaseRepo = purchaseRepo;
        this.dayCloseRepo = dayCloseRepo;
        this.quoteService = quoteService;
        this.jobService = jobService;
        this.supplierService = supplierService;
        this.ledgerService = ledgerService;
        this.unmatchedRepo = unmatchedRepo;
        this.startHour = startHour;
        this.endHour = endHour;
        this.zone = zone;
        this.clock = clock;
    }

    // ---------------------------------------------------------------- step 1

    public enum Outcome { YES, NO, LATER }

    public record Decision(Long quoteId, Outcome outcome, BigDecimal agreedPrice) {
    }

    /** Quotes nobody has decided on yet, newest first, up to UNDECIDED_QUOTE_DAYS back from the day. */
    public List<Quote> undecidedQuotes(LocalDate day) {
        return quoteRepo.findByConvertedToJobIdIsNullAndDeclinedOnIsNullAndDateBetweenOrderByDateDescIdDesc(
                day.minusDays(UNDECIDED_QUOTE_DAYS), day);
    }

    /** YES converts to an open job charged the agreed price (quote total if left blank); NO declines; LATER does nothing. */
    @Transactional
    public void recordDecisions(LocalDate day, List<Decision> decisions) {
        for (Decision decision : decisions) {
            if (decision.outcome() == Outcome.YES) {
                if (decision.agreedPrice() != null && decision.agreedPrice().signum() < 0) {
                    throw new IllegalArgumentException("Agreed price can't be negative");
                }
                quoteService.convertToJob(decision.quoteId(), decision.agreedPrice());
            } else if (decision.outcome() == Outcome.NO) {
                quoteService.decline(decision.quoteId(), day);
            }
        }
    }

    // ---------------------------------------------------------------- step 2

    /** Accepted jobs (converted from a quote) that haven't started, oldest first. Voided ones are left out. */
    public List<Job> openJobs(LocalDate day) {
        List<Job> jobs = new ArrayList<>();
        for (Quote quote : quoteRepo.findByConvertedToJobIdIsNotNullAndDateBetween(day.minusDays(OPEN_JOB_DAYS), day)) {
            jobRepo.findById(quote.getConvertedToJobId())
                    .filter(job -> job.getStartedOn() == null)
                    .filter(job -> !isVoided(job))
                    .ifPresent(jobs::add);
        }
        jobs.sort((a, b) -> a.getId().compareTo(b.getId()));
        return jobs;
    }

    @Transactional
    public void markStarted(LocalDate day, Collection<Long> jobIds) {
        Set<Long> open = new HashSet<>();
        openJobs(day).forEach(job -> open.add(job.getId()));
        for (Long jobId : jobIds) {
            if (open.contains(jobId)) {
                jobService.markStarted(jobId, day);
            }
        }
    }

    // ---------------------------------------------------------------- step 3/4

    /** A quoted part on a started job, with what's been recorded against it so far. */
    public record QuotedPart(QuoteItem item, PartPurchase purchase, BigDecimal lastCost, String lastSupplierName) {
    }

    public record StartedJob(Job job, Quote quote, List<QuotedPart> quotedParts, List<PartPurchase> extras) {
        public BigDecimal partsCost() {
            BigDecimal total = BigDecimal.ZERO;
            for (QuotedPart part : quotedParts) {
                if (part.purchase() != null) {
                    total = total.add(part.purchase().getCost());
                }
            }
            for (PartPurchase extra : extras) {
                total = total.add(extra.getCost());
            }
            return total;
        }
    }

    /** Jobs from quotes that started on this day -- the ones whose parts get asked about. */
    public List<StartedJob> startedJobs(LocalDate day) {
        List<StartedJob> result = new ArrayList<>();
        for (Job job : jobRepo.findByStartedOnOrderByIdAsc(day)) {
            Optional<Quote> quote = quoteService.quoteForJob(job.getId());
            if (quote.isEmpty() || isVoided(job)) {
                continue;
            }
            List<QuoteItem> items = quoteItemRepo.findByQuoteId(quote.get().getId());
            Set<Long> itemIds = new HashSet<>();
            items.forEach(i -> itemIds.add(i.getId()));

            Map<Long, PartPurchase> byItem = new HashMap<>();
            List<PartPurchase> extras = new ArrayList<>();
            for (PartPurchase purchase : purchaseRepo.findByJobIdOrderByIdAsc(job.getId())) {
                if (purchase.getQuoteItemId() != null && itemIds.contains(purchase.getQuoteItemId())) {
                    byItem.put(purchase.getQuoteItemId(), purchase);
                } else {
                    extras.add(purchase);
                }
            }

            List<QuotedPart> parts = new ArrayList<>();
            for (QuoteItem item : items) {
                PartPurchase purchase = byItem.get(item.getId());
                PartPurchase last = purchase == null ? lastPurchaseOf(item.getPartName()) : null;
                parts.add(new QuotedPart(item, purchase,
                        last == null ? null : last.getCost(),
                        last == null ? null : supplierName(last.getSupplierId())));
            }
            result.add(new StartedJob(job, quote.get(), parts, extras));
        }
        return result;
    }

    /** One quoted part's answer. Blank cost = not known yet (and clears an earlier answer). */
    public record PartCost(Long quoteItemId, BigDecimal cost, String supplierName) {
    }

    @Transactional
    public void savePartCosts(LocalDate day, List<PartCost> answers) {
        Map<Long, Job> jobByItem = new HashMap<>();
        for (StartedJob started : startedJobs(day)) {
            started.quotedParts().forEach(p -> jobByItem.put(p.item().getId(), started.job()));
        }

        Changes changes = new Changes();
        for (PartCost answer : answers) {
            Job job = jobByItem.get(answer.quoteItemId());
            if (job == null) {
                continue;
            }
            Optional<PartPurchase> existing = purchaseRepo.findFirstByQuoteItemId(answer.quoteItemId());
            if (answer.cost() == null) {
                existing.ifPresent(p -> {
                    changes.touch(p);
                    purchaseRepo.delete(p);
                });
                continue;
            }
            requireNotNegative(answer.cost());
            QuoteItem item = quoteItemRepo.findById(answer.quoteItemId()).orElseThrow();
            PartPurchase purchase = existing.orElseGet(PartPurchase::new);
            changes.touch(purchase);
            purchase.setJobId(job.getId());
            purchase.setQuoteItemId(item.getId());
            purchase.setPartName(item.getPartName());
            purchase.setCost(answer.cost());
            purchase.setSupplierId(supplierIdFor(answer.supplierName()));
            purchase.setDate(day);
            changes.touch(purchaseRepo.save(purchase));
        }
        sync(changes, day);
    }

    /** An extra part. id null = new; remove = delete an existing one. */
    public record ExtraPart(Long id, Long jobId, String partName, BigDecimal cost, String supplierName, boolean remove) {
    }

    @Transactional
    public void saveExtras(LocalDate day, List<ExtraPart> extras) {
        Set<Long> startedJobIds = new HashSet<>();
        startedJobs(day).forEach(s -> startedJobIds.add(s.job().getId()));

        Changes changes = new Changes();
        for (ExtraPart extra : extras) {
            if (extra.id() != null) {
                PartPurchase purchase = purchaseRepo.findById(extra.id()).orElse(null);
                if (purchase == null || !day.equals(purchase.getDate()) || purchase.getQuoteItemId() != null
                        && quoteItemRepo.existsById(purchase.getQuoteItemId())) {
                    continue;
                }
                changes.touch(purchase);
                if (extra.remove() || extra.cost() == null || !StringUtils.hasText(extra.partName())) {
                    purchaseRepo.delete(purchase);
                    continue;
                }
                requireNotNegative(extra.cost());
                purchase.setPartName(extra.partName().trim());
                purchase.setCost(extra.cost());
                purchase.setSupplierId(supplierIdFor(extra.supplierName()));
                if (extra.jobId() != null && startedJobIds.contains(extra.jobId())) {
                    purchase.setJobId(extra.jobId());
                }
                changes.touch(purchaseRepo.save(purchase));
            } else {
                if (extra.remove() || extra.cost() == null || !StringUtils.hasText(extra.partName())
                        || extra.jobId() == null || !startedJobIds.contains(extra.jobId())) {
                    continue;
                }
                requireNotNegative(extra.cost());
                PartPurchase purchase = new PartPurchase();
                purchase.setJobId(extra.jobId());
                purchase.setPartName(extra.partName().trim());
                purchase.setCost(extra.cost());
                purchase.setSupplierId(supplierIdFor(extra.supplierName()));
                purchase.setDate(day);
                changes.touch(purchaseRepo.save(purchase));
            }
        }
        sync(changes, day);
    }

    /**
     * The day a job's parts were recorded on the close, if they were. Such a
     * job's parts cost is the sum of what was bought, so it's changed there
     * rather than on Edit Job -- otherwise the two would overwrite each other.
     */
    public Optional<LocalDate> partsRecordedOn(Long jobId) {
        return purchaseRepo.findByJobIdOrderByIdAsc(jobId).stream().map(PartPurchase::getDate).findFirst();
    }

    // ---------------------------------------------------------------- step 5

    public record SupplierDay(Supplier supplier, List<PartPurchase> parts, BigDecimal bought, BigDecimal paidThatDay,
                              BigDecimal owedNow) {
    }

    /** Every supplier something was bought from on the day, with the parts. */
    public List<SupplierDay> supplierDays(LocalDate day) {
        Map<Long, List<PartPurchase>> bySupplier = new LinkedHashMap<>();
        for (PartPurchase purchase : purchaseRepo.findByDateOrderByIdAsc(day)) {
            if (purchase.getSupplierId() != null) {
                bySupplier.computeIfAbsent(purchase.getSupplierId(), id -> new ArrayList<>()).add(purchase);
            }
        }
        List<SupplierDay> result = new ArrayList<>();
        bySupplier.forEach((supplierId, parts) -> supplierService.findById(supplierId).ifPresent(s -> result.add(
                new SupplierDay(s, parts, sum(parts), supplierService.paidOn(supplierId, day),
                        supplierService.owedTo(supplierId)))));
        return result;
    }

    /** Parts bought on the day with no supplier (own stock, one-off cash buys) -- shown, but owed to nobody. */
    public List<PartPurchase> noSupplierParts(LocalDate day) {
        return purchaseRepo.findByDateOrderByIdAsc(day).stream().filter(p -> p.getSupplierId() == null).toList();
    }

    @Transactional
    public void recordSupplierPayments(LocalDate day, Map<Long, BigDecimal> paidBySupplier) {
        paidBySupplier.forEach((supplierId, amount) -> {
            if (amount != null) {
                supplierService.recordPaymentTotal(supplierId, day, amount);
            }
        });
    }

    @Transactional
    public void finish(LocalDate day) {
        DayClose close = dayCloseRepo.findById(day).orElseGet(DayClose::new);
        close.setDate(day);
        close.setCompletedAt(Instant.now(clock));
        dayCloseRepo.save(close);
    }

    public boolean isFinished(LocalDate day) {
        return dayCloseRepo.existsById(day);
    }

    // ---------------------------------------------------------------- banner

    /** Today from startHour onwards, yesterday until endHour the next morning; null outside the window. */
    public LocalDate dayBeingAsked() {
        ZonedDateTime now = ZonedDateTime.now(clock.withZone(zone));
        if (now.getHour() >= startHour) {
            return now.toLocalDate();
        }
        if (now.getHour() < endHour) {
            return now.toLocalDate().minusDays(1);
        }
        return null;
    }

    /** What the banner says, or null for no banner (outside the window, day finished, or nothing to ask). */
    public String bannerText() {
        LocalDate day = dayBeingAsked();
        if (day == null || isFinished(day)) {
            return null;
        }
        int toMatch = moneyToMatch();
        boolean anythingToAsk = quoteRepo.countByDate(day) > 0
                || !openJobs(day).isEmpty()
                || !startedJobs(day).isEmpty()
                || toMatch > 0;
        if (!anythingToAsk) {
            return null;
        }
        String when = day.equals(today()) ? "today" : "yesterday";
        return "Close off " + when + ": who went ahead, what started, what you bought"
                + (toMatch == 0 ? "" : toMatch == 1 ? " — and 1 payment to match" : " — and " + toMatch + " payments to match");
    }

    /** Payments put aside from Telegram that still need saying who they were from. */
    public int moneyToMatch() {
        return unmatchedRepo.findByMatchedJobIdIsNullAndDismissedFalseOrderByReceivedOnAscIdAsc().size();
    }

    public LocalDate today() {
        return LocalDate.now(clock.withZone(zone));
    }

    // ---------------------------------------------------------------- ledger sync

    /** Jobs and (supplier, day) pairs whose totals a batch of edits may have changed -- old and new values both. */
    private static final class Changes {
        final Set<Long> jobIds = new LinkedHashSet<>();
        final Set<Map.Entry<Long, LocalDate>> supplierDays = new LinkedHashSet<>();

        void touch(PartPurchase purchase) {
            if (purchase.getJobId() != null) {
                jobIds.add(purchase.getJobId());
            }
            if (purchase.getSupplierId() != null && purchase.getDate() != null) {
                supplierDays.add(Map.entry(purchase.getSupplierId(), purchase.getDate()));
            }
        }
    }

    private void sync(Changes changes, LocalDate day) {
        for (Long jobId : changes.jobIds) {
            jobService.updatePartsCost(jobId, sum(purchaseRepo.findByJobIdOrderByIdAsc(jobId)), day);
        }
        for (Map.Entry<Long, LocalDate> key : changes.supplierDays) {
            ledgerService.adjustSupplierPurchase(key.getKey(), key.getValue(),
                    sum(purchaseRepo.findBySupplierIdAndDate(key.getKey(), key.getValue())), "parts bought");
        }
    }

    // ---------------------------------------------------------------- helpers

    private Long supplierIdFor(String name) {
        Supplier supplier = supplierService.findOrCreate(name);
        return supplier == null ? null : supplier.getId();
    }

    private String supplierName(Long supplierId) {
        return supplierService.findById(supplierId).map(Supplier::getName).orElse(null);
    }

    private PartPurchase lastPurchaseOf(String partName) {
        return StringUtils.hasText(partName)
                ? purchaseRepo.findFirstByPartNameIgnoreCaseOrderByIdDesc(partName.trim()).orElse(null)
                : null;
    }

    private static boolean isVoided(Job job) {
        return isZero(job.getCachedCharge()) && isZero(job.getCachedPaid());
    }

    private static boolean isZero(BigDecimal value) {
        return value == null || value.signum() == 0;
    }

    private static void requireNotNegative(BigDecimal amount) {
        if (amount.signum() < 0) {
            throw new IllegalArgumentException("Cost can't be negative");
        }
    }

    private static BigDecimal sum(List<PartPurchase> purchases) {
        return purchases.stream().map(PartPurchase::getCost).filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }
}
