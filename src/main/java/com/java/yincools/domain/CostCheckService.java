package com.java.yincools.domain;

import com.java.yincools.domain.model.EntryType;
import com.java.yincools.domain.model.LedgerEntry;
import com.java.yincools.domain.model.Quote;
import com.java.yincools.domain.model.QuoteItem;
import com.java.yincools.domain.model.Supplier;
import com.java.yincools.persistence.LedgerRepository;
import com.java.yincools.persistence.QuoteItemRepository;
import com.java.yincools.persistence.QuoteRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The end-of-day cost check: for every line Dad quoted on a day, what did
 * that part actually cost him, and which supplier did he buy it from?
 *
 * The answers live on QuoteItem (the detail). The money facts they imply are
 * pushed to the ledger by syncQuote():
 *  - SUPPLIER_PURCHASE per (supplier, quote) -- what we owe each supplier;
 *  - the job's PARTS_COST, if the quote has become a job -- so profit is real.
 *
 * Asked from app.cost-check.start-hour (default 16:00) until
 * app.cost-check.end-hour the next morning (default 09:00), Lagos time.
 * Outside that window nothing nags; he reaches an older day by finding the
 * quote (History → quote → "Enter actual costs").
 */
@Service
public class CostCheckService {

    private final QuoteItemRepository quoteItemRepo;
    private final QuoteRepository quoteRepo;
    private final LedgerRepository ledgerRepo;
    private final LedgerService ledgerService;
    private final SupplierService supplierService;
    private final JobService jobService;
    private final int startHour;
    private final int endHour;
    private final ZoneId zone;
    private final Clock clock;

    @Autowired
    public CostCheckService(QuoteItemRepository quoteItemRepo, QuoteRepository quoteRepo, LedgerRepository ledgerRepo,
                            LedgerService ledgerService, SupplierService supplierService, JobService jobService,
                            @Value("${app.cost-check.start-hour:16}") int startHour,
                            @Value("${app.cost-check.end-hour:9}") int endHour,
                            @Value("${app.zone:Africa/Lagos}") String zone) {
        this(quoteItemRepo, quoteRepo, ledgerRepo, ledgerService, supplierService, jobService,
                startHour, endHour, ZoneId.of(zone), Clock.system(ZoneId.of(zone)));
    }

    CostCheckService(QuoteItemRepository quoteItemRepo, QuoteRepository quoteRepo, LedgerRepository ledgerRepo,
                     LedgerService ledgerService, SupplierService supplierService, JobService jobService,
                     int startHour, int endHour, ZoneId zone, Clock clock) {
        this.quoteItemRepo = quoteItemRepo;
        this.quoteRepo = quoteRepo;
        this.ledgerRepo = ledgerRepo;
        this.ledgerService = ledgerService;
        this.supplierService = supplierService;
        this.jobService = jobService;
        this.startHour = startHour;
        this.endHour = endHour;
        this.zone = zone;
        this.clock = clock;
    }

    /** One answer from the form. Blank cost = leave unanswered; blank supplier = no supplier (own stock, labour). */
    public record CostAnswer(Long itemId, BigDecimal actualCost, String supplierName) {
    }

    public record QuoteLines(Quote quote, List<Line> lines) {
        public BigDecimal quotedTotal() {
            return lines.stream().map(l -> l.item().getAmount()).reduce(BigDecimal.ZERO, BigDecimal::add);
        }
    }

    /**
     * supplierName is the current answer. lastCost/lastSupplierName are what
     * this part cost the most recent time it was answered (unanswered lines
     * only) -- one tap on the screen copies them in.
     */
    public record Line(QuoteItem item, String supplierName, BigDecimal lastCost, String lastSupplierName) {
    }

    /** Per supplier used that day: bought, paid that day, and what we owe them overall right now. */
    public record SupplierDay(Supplier supplier, BigDecimal boughtThatDay, BigDecimal paidThatDay, BigDecimal owedNow) {
    }

    public record DaySummary(BigDecimal quoted, BigDecimal costOfAnswered, BigDecimal quotedOfAnswered,
                             int answered, int total, List<SupplierDay> suppliers) {
        public BigDecimal margin() {
            return quotedOfAnswered.subtract(costOfAnswered);
        }

        public boolean complete() {
            return answered == total;
        }
    }

    public List<QuoteLines> linesFor(LocalDate date) {
        Map<Long, List<Line>> byQuote = new LinkedHashMap<>();
        Map<Long, String> supplierNames = new HashMap<>();
        for (QuoteItem item : quoteItemRepo.findItemsQuotedOn(date)) {
            String supplierName = item.getSupplierId() == null ? null
                    : supplierNames.computeIfAbsent(item.getSupplierId(),
                            id -> supplierService.findById(id).map(Supplier::getName).orElse(null));
            QuoteItem last = item.getActualCost() == null ? lastAnswered(item) : null;
            byQuote.computeIfAbsent(item.getQuoteId(), id -> new ArrayList<>())
                    .add(new Line(item, supplierName,
                            last == null ? null : last.getActualCost(),
                            last == null ? null : supplierService.findById(last.getSupplierId()).map(Supplier::getName).orElse(null)));
        }
        List<QuoteLines> result = new ArrayList<>();
        byQuote.forEach((quoteId, lines) -> quoteRepo.findById(quoteId)
                .ifPresent(quote -> result.add(new QuoteLines(quote, lines))));
        return result;
    }

    public DaySummary summaryFor(LocalDate date) {
        List<QuoteItem> items = quoteItemRepo.findItemsQuotedOn(date);
        BigDecimal quoted = BigDecimal.ZERO;
        BigDecimal cost = BigDecimal.ZERO;
        BigDecimal quotedOfAnswered = BigDecimal.ZERO;
        int answered = 0;
        Map<Long, BigDecimal> boughtBySupplier = new LinkedHashMap<>();
        for (QuoteItem item : items) {
            quoted = quoted.add(item.getAmount());
            if (item.getActualCost() != null) {
                answered++;
                cost = cost.add(item.getActualCost());
                quotedOfAnswered = quotedOfAnswered.add(item.getAmount());
                if (item.getSupplierId() != null) {
                    boughtBySupplier.merge(item.getSupplierId(), item.getActualCost(), BigDecimal::add);
                }
            }
        }
        List<SupplierDay> suppliers = new ArrayList<>();
        boughtBySupplier.forEach((supplierId, bought) -> supplierService.findById(supplierId).ifPresent(s ->
                suppliers.add(new SupplierDay(s, bought, supplierService.paidOn(supplierId, date),
                        supplierService.owedTo(supplierId)))));
        return new DaySummary(quoted, cost, quotedOfAnswered, answered, items.size(), suppliers);
    }

    /**
     * Saves whatever was filled in, then re-syncs the ledger for every quote
     * touched. Only lines on quotes from the given date are written, so a
     * stale or tampered form can't reach another day.
     */
    @Transactional
    public int recordAnswers(LocalDate date, List<CostAnswer> answers) {
        Map<Long, QuoteItem> itemsOnDay = new LinkedHashMap<>();
        quoteItemRepo.findItemsQuotedOn(date).forEach(item -> itemsOnDay.put(item.getId(), item));

        Set<Long> touchedQuotes = new HashSet<>();
        int saved = 0;
        for (CostAnswer answer : answers) {
            QuoteItem item = itemsOnDay.get(answer.itemId());
            if (item == null || answer.actualCost() == null) {
                continue;
            }
            if (answer.actualCost().signum() < 0) {
                throw new IllegalArgumentException("Cost can't be negative");
            }
            Supplier supplier = supplierService.findOrCreate(answer.supplierName());
            item.setActualCost(answer.actualCost());
            item.setSupplierId(supplier == null ? null : supplier.getId());
            quoteItemRepo.save(item);
            touchedQuotes.add(item.getQuoteId());
            saved++;
        }
        touchedQuotes.forEach(this::syncQuote);
        return saved;
    }

    /**
     * Brings the ledger in line with a quote's current line answers. Safe to
     * call any time (after answering, after editing the quote, after
     * converting it) -- every write is an adjust() to a stated total, so
     * calling it twice changes nothing the second time.
     */
    @Transactional
    public void syncQuote(Long quoteId) {
        Quote quote = quoteRepo.findById(quoteId).orElse(null);
        if (quote == null) {
            return;
        }
        List<QuoteItem> items = quoteItemRepo.findByQuoteId(quoteId);

        Map<Long, BigDecimal> bySupplier = new HashMap<>();
        BigDecimal answeredCost = BigDecimal.ZERO;
        boolean anyAnswered = false;
        for (QuoteItem item : items) {
            if (item.getActualCost() == null) {
                continue;
            }
            anyAnswered = true;
            answeredCost = answeredCost.add(item.getActualCost());
            if (item.getSupplierId() != null) {
                bySupplier.merge(item.getSupplierId(), item.getActualCost(), BigDecimal::add);
            }
        }

        // Suppliers previously recorded for this quote but no longer on any line go back to zero.
        for (LedgerEntry entry : ledgerRepo.findByTypeAndQuoteId(EntryType.SUPPLIER_PURCHASE, quoteId)) {
            bySupplier.putIfAbsent(entry.getSupplierId(), BigDecimal.ZERO);
        }
        String note = String.format("QT-%06d", quoteId);
        bySupplier.forEach((supplierId, total) ->
                ledgerService.adjustSupplierPurchase(supplierId, quoteId, quote.getDate(), total, note));

        if (anyAnswered && quote.getConvertedToJobId() != null) {
            jobService.updatePartsCost(quote.getConvertedToJobId(), answeredCost);
        }
    }

    /** Recent days (newest first, up to 30 back) that still have unanswered lines -- listed on the screen, not nagged about. */
    public List<LocalDate> daysWaiting() {
        LocalDate today = today();
        return quoteItemRepo.findDatesWithUnansweredCosts(today.minusDays(30), today);
    }

    /**
     * The day the reminder is currently about, or null outside the window:
     * today from startHour onwards, yesterday until endHour the next morning.
     */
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

    /** What the banner on the main screens says, or null for no banner. */
    public String bannerText() {
        LocalDate day = dayBeingAsked();
        if (day == null) {
            return null;
        }
        long count = quoteItemRepo.countUnansweredCosts(day, day);
        if (count == 0) {
            return null;
        }
        String when = day.equals(today()) ? "today" : "yesterday";
        return count == 1
                ? "What did the 1 part you quoted " + when + " actually cost?"
                : "What did the " + count + " parts you quoted " + when + " actually cost?";
    }

    public LocalDate today() {
        return LocalDate.now(clock.withZone(zone));
    }

    private QuoteItem lastAnswered(QuoteItem item) {
        if (!StringUtils.hasText(item.getPartName())) {
            return null;
        }
        return quoteItemRepo.findTopByPartNameIgnoreCaseAndActualCostIsNotNullOrderByIdDesc(item.getPartName().trim())
                .orElse(null);
    }
}
