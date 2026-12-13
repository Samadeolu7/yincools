package com.java.yincools.domain;

import com.java.yincools.domain.model.Customer;
import com.java.yincools.domain.model.Job;
import com.java.yincools.domain.model.Quote;
import com.java.yincools.domain.model.UnmatchedPayment;
import com.java.yincools.persistence.QuoteRepository;
import com.java.yincools.persistence.UnmatchedPaymentRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Working out who a payment is from -- shared by the Telegram bot and the
 * app's "money to match" page:
 *
 *  - candidates(): everyone who owes, most likely first;
 *  - search(): find someone who owes by name, plate or phone;
 *  - quotesWaiting() / payQuote(): a deposit on a quote nobody has said yes
 *    to yet -- the quote goes ahead at its quoted price, then the payment;
 *  - park() / match() / dismiss(): money he can't place yet, kept aside
 *    (see UnmatchedPayment) until he can.
 */
@Service
public class PaymentMatchService {

    static final int QUOTE_DAYS = 30;

    private static final Set<String> FILLER = Set.of("paid", "pay", "sent", "send", "has", "have", "just", "naira",
            "ngn", "from", "the", "for", "transfer", "transferred", "received", "me", "to", "of", "and");
    private static final Pattern MONEY = Pattern.compile("(?i)(?:₦|ngn|n)?\\s*\\d[\\d,]*(?:\\.\\d+)?\\s*(?:k|m)?\\b");

    private final InsightService insightService;
    private final JobService jobService;
    private final QuoteService quoteService;
    private final QuoteRepository quoteRepo;
    private final CustomerService customerService;
    private final VehicleService vehicleService;
    private final UnmatchedPaymentRepository unmatchedRepo;

    public PaymentMatchService(InsightService insightService, JobService jobService, QuoteService quoteService,
                               QuoteRepository quoteRepo, CustomerService customerService,
                               VehicleService vehicleService, UnmatchedPaymentRepository unmatchedRepo) {
        this.insightService = insightService;
        this.jobService = jobService;
        this.quoteService = quoteService;
        this.quoteRepo = quoteRepo;
        this.customerService = customerService;
        this.vehicleService = vehicleService;
        this.unmatchedRepo = unmatchedRepo;
    }

    // ---------------------------------------------------------------- who owes

    /**
     * Everyone who owes, ranked by how likely they are to be this payment:
     * a name in the message, then owing exactly this amount, then owing at
     * least this amount, then everyone else -- most recent job first within
     * each group. amount and nameHint may be null.
     */
    public List<Job> candidates(BigDecimal amount, String nameHint) {
        List<String> hintWords = words(nameHint).stream()
                .filter(w -> w.length() >= 2 && !FILLER.contains(w)).toList();
        Map<Job, Integer> rank = new LinkedHashMap<>();
        for (Job job : insightService.debtorList()) {
            int r = 3;
            String label = label(job).toLowerCase(Locale.ROOT);
            if (!hintWords.isEmpty() && hintWords.stream().anyMatch(label::contains)) {
                r = 0;
            } else if (amount != null && balance(job).compareTo(amount) == 0) {
                r = 1;
            } else if (amount != null && balance(job).compareTo(amount) > 0) {
                r = 2;
            }
            rank.put(job, r);
        }
        return rank.keySet().stream()
                .sorted(Comparator.<Job>comparingInt(rank::get)
                        .thenComparing(Job::getDate, Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(Job::getId, Comparator.reverseOrder()))
                .toList();
    }

    /**
     * People who owe whose name, vehicle or plate contains every word typed,
     * or whose phone number contains the digits typed (4 or more). Most
     * recent job first.
     */
    public List<Job> search(String query) {
        List<String> queryWords = words(query).stream().filter(w -> !w.matches("\\d+")).toList();
        String digits = query == null ? "" : query.replaceAll("\\D", "");
        if (queryWords.isEmpty() && digits.length() < 4) {
            return List.of();
        }
        return candidates(null, null).stream().filter(job -> {
            String text = label(job).toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
            String compact = text.replace(" ", "");
            boolean wordsMatch = !queryWords.isEmpty()
                    && queryWords.stream().allMatch(w -> text.contains(w) || compact.contains(w));
            String phone = jobService.customerFor(job).map(Customer::getPhone).orElse("");
            boolean phoneMatch = digits.length() >= 4 && phone != null && phone.replaceAll("\\D", "").contains(
                    digits.startsWith("234") ? digits.substring(3) : digits.startsWith("0") ? digits.substring(1) : digits);
            return wordsMatch || phoneMatch;
        }).toList();
    }

    // ---------------------------------------------------------------- quotes

    /** Quotes from the last 30 days nobody has said yes or no to, newest first. */
    public List<Quote> quotesWaiting(LocalDate today) {
        return quoteRepo.findByConvertedToJobIdIsNullAndDeclinedOnIsNullAndDateBetweenOrderByDateDescIdDesc(
                today.minusDays(QUOTE_DAYS), today);
    }

    public Quote quote(Long quoteId) {
        return quoteService.get(quoteId);
    }

    public BigDecimal quotedTotal(Quote quote) {
        return quoteService.totalFor(quote.getId());
    }

    /** The job a quote turned into, if it has. */
    public Optional<Job> jobFor(Quote quote) {
        return Optional.ofNullable(quote.getConvertedToJobId()).map(jobService::get);
    }

    /**
     * A deposit on a waiting quote: the customer has gone ahead, so the
     * quote becomes an open job at its quoted price (as if he'd said Yes on
     * the evening close without changing the price). Returns that job --
     * the payment itself is recorded by the caller like any other.
     */
    @Transactional
    public Job acceptQuote(Long quoteId) {
        return quoteService.convertToJob(quoteId, null);
    }

    // ---------------------------------------------------------------- put aside

    /**
     * Keeps money aside to match later. A second call from the same Telegram
     * message (a double tap) returns empty instead of putting it aside again.
     */
    @Transactional
    public Optional<UnmatchedPayment> park(BigDecimal amount, LocalDate receivedOn, String note, Long sourceMessageId) {
        if (amount == null || amount.signum() <= 0) {
            throw new IllegalArgumentException("Amount must be more than zero");
        }
        if (sourceMessageId != null && unmatchedRepo.existsBySourceMessageId(sourceMessageId)) {
            return Optional.empty();
        }
        UnmatchedPayment payment = new UnmatchedPayment();
        payment.setAmount(amount);
        payment.setReceivedOn(receivedOn);
        payment.setNote(StringUtils.hasText(note) ? truncate(note.trim(), 500) : null);
        payment.setSourceMessageId(sourceMessageId);
        payment.setCreatedAt(Instant.now());
        return Optional.of(unmatchedRepo.save(payment));
    }

    public List<UnmatchedPayment> openUnmatched() {
        return unmatchedRepo.findByMatchedJobIdIsNullAndDismissedFalseOrderByReceivedOnAscIdAsc();
    }

    public BigDecimal openUnmatchedTotal() {
        return openUnmatched().stream().map(UnmatchedPayment::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    public Optional<UnmatchedPayment> findUnmatched(Long id) {
        return unmatchedRepo.findById(id);
    }

    /**
     * It was from this job's customer: recorded as a payment on the job,
     * dated the day the money came in. False if it was already sorted out
     * (a double tap, or done from the app and Telegram both).
     */
    @Transactional
    public boolean match(Long unmatchedId, Long jobId, LocalDate today) {
        UnmatchedPayment payment = unmatchedRepo.findById(unmatchedId).orElse(null);
        if (payment == null || !payment.isOpen()) {
            return false;
        }
        Job job = jobService.get(jobId);
        BigDecimal paid = job.getCachedPaid() == null ? BigDecimal.ZERO : job.getCachedPaid();
        jobService.recordPaymentOn(jobId, paid.add(payment.getAmount()), payment.getReceivedOn());
        payment.setMatchedJobId(jobId);
        payment.setResolvedOn(today);
        unmatchedRepo.save(payment);
        return true;
    }

    /** It was a deposit on a waiting quote: the quote goes ahead, then it's matched to that job. */
    @Transactional
    public boolean matchToQuote(Long unmatchedId, Long quoteId, LocalDate today) {
        UnmatchedPayment payment = unmatchedRepo.findById(unmatchedId).orElse(null);
        if (payment == null || !payment.isOpen()) {
            return false;
        }
        return match(unmatchedId, acceptQuote(quoteId).getId(), today);
    }

    /** Not a customer payment after all -- nothing recorded. */
    @Transactional
    public boolean dismiss(Long unmatchedId, LocalDate today) {
        UnmatchedPayment payment = unmatchedRepo.findById(unmatchedId).orElse(null);
        if (payment == null || !payment.isOpen()) {
            return false;
        }
        payment.setDismissed(true);
        payment.setResolvedOn(today);
        unmatchedRepo.save(payment);
        return true;
    }

    // ---------------------------------------------------------------- labels

    /** "Bode — Toyota Camry (ABC123)", or "Walk-in #12". */
    public String label(Job job) {
        String customer = jobService.customerFor(job)
                .map(c -> StringUtils.hasText(c.getName()) ? c.getName() : c.getPhone()).orElse(null);
        return join(customer, jobService.vehicleLabelFor(job), "Walk-in #" + job.getId());
    }

    public String label(Quote quote) {
        String customer = quote.getCustomerId() == null ? null : customerService.findById(quote.getCustomerId())
                .map(c -> StringUtils.hasText(c.getName()) ? c.getName() : c.getPhone()).orElse(null);
        return join(customer, vehicleService.labelFor(quote.getVehicleId(), quote.getVehicleNote()),
                "Quote #" + quote.getId());
    }

    /** The words of a message that aren't the amount -- a clue to who sent it. */
    public static String nameHint(String text) {
        if (text == null) {
            return null;
        }
        String hint = MONEY.matcher(text).replaceAll(" ").replaceAll("[^\\p{L}\\s]", " ").trim();
        return hint.isEmpty() ? null : hint;
    }

    // ---------------------------------------------------------------- helpers

    private static String join(String customer, String vehicle, String fallback) {
        String joined = String.join(" — ", Stream.of(customer, vehicle).filter(StringUtils::hasText).toList());
        return StringUtils.hasText(joined) ? joined : fallback;
    }

    private static List<String> words(String text) {
        if (!StringUtils.hasText(text)) {
            return List.of();
        }
        return Stream.of(text.toLowerCase(Locale.ROOT).split("[^\\p{L}\\d]+")).filter(w -> !w.isEmpty()).toList();
    }

    private static BigDecimal balance(Job job) {
        return job.getCachedBalance() == null ? BigDecimal.ZERO : job.getCachedBalance();
    }

    private static String truncate(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max);
    }
}
