package com.java.yincools.domain;

import com.java.yincools.domain.model.Customer;
import com.java.yincools.domain.model.Job;
import com.java.yincools.domain.model.Quote;
import com.java.yincools.domain.model.QuoteItem;
import com.java.yincools.domain.model.WorkType;
import com.java.yincools.domain.model.Vehicle;
import com.java.yincools.persistence.CustomerRepository;
import com.java.yincools.persistence.JobRepository;
import com.java.yincools.persistence.QuoteItemRepository;
import com.java.yincools.persistence.QuoteRepository;
import com.java.yincools.persistence.VehicleRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Past jobs and quotes, searchable by plate / car / customer text and by date range.
 *
 * Plates are often typed into the car description ("Camry ABC-123" or
 * "Camry (ABC123)") rather than the plate field, and walk-ins keep theirs
 * in the free-text note, so the text search deliberately doesn't rely on
 * Vehicle.plateNumber alone: every searchable field is compared in the same
 * letters-and-digits-only form VehicleService.normalizePlate uses, which
 * makes "abc 123", "ABC-123" and "ABC123" all find the same job wherever the
 * plate was written. Nothing stored is rewritten to make that work.
 */
@Service
@RequiredArgsConstructor
public class HistoryService {

    public static final int MAX_RESULTS = 100;

    private final JobRepository jobRepo;
    private final QuoteRepository quoteRepo;
    private final QuoteItemRepository quoteItemRepo;
    private final VehicleRepository vehicleRepo;
    private final CustomerRepository customerRepo;

    /**
     * One row of history -- a job or a quote. balance is null for a quote
     * (nothing is owed on a proposal); convertedToJobId is only set on a
     * quote that was accepted.
     */
    public record Entry(boolean quote, Long id, LocalDate date, WorkType workType, String customerLabel,
                         String vehicleLabel, String plateNumber, BigDecimal amount, BigDecimal balance,
                         Long convertedToJobId) {

        public String url() {
            return (quote ? "/quotes/" : "/jobs/") + id + (quote ? "" : "/receipt");
        }
    }

    /** Newest first; null/blank query and null dates mean "don't filter on that". */
    @Transactional(readOnly = true)
    public List<Entry> search(String query, LocalDate from, LocalDate to) {
        LocalDate start = from != null ? from : LocalDate.of(1970, 1, 1);
        LocalDate end = to != null ? to : LocalDate.of(9999, 12, 31);
        if (start.isAfter(end)) {
            LocalDate swap = start;
            start = end;
            end = swap;
        }

        List<Job> jobs = jobRepo.findByDateBetweenOrderByDateDescIdDesc(start, end);
        List<Quote> quotes = quoteRepo.findByDateBetweenOrderByDateDescIdDesc(start, end);

        Map<Long, Vehicle> vehicles = vehicleRepo.findAllById(
                        Stream.concat(jobs.stream().map(Job::getVehicleId), quotes.stream().map(Quote::getVehicleId))
                                .filter(Objects::nonNull).distinct().toList())
                .stream().collect(Collectors.toMap(Vehicle::getId, Function.identity()));
        Map<Long, Customer> customers = customerRepo.findAllById(
                        Stream.concat(jobs.stream().map(Job::getCustomerId), quotes.stream().map(Quote::getCustomerId))
                                .filter(Objects::nonNull).distinct().toList())
                .stream().collect(Collectors.toMap(Customer::getId, Function.identity()));

        List<String> tokens = tokens(query);
        String wholeQuery = normalize(query);

        List<Entry> entries = new ArrayList<>();
        for (Job job : jobs) {
            Vehicle vehicle = vehicles.get(job.getVehicleId());
            Customer customer = customers.get(job.getCustomerId());
            if (matches(vehicle, job.getVehicleNote(), customer, wholeQuery, tokens)) {
                entries.add(entry(false, job.getId(), job.getDate(), job.getWorkType(), vehicle, job.getVehicleNote(),
                        customer, job.getCachedCharge(), job.getCachedBalance(), null));
            }
        }
        for (Quote quote : quotes) {
            Vehicle vehicle = vehicles.get(quote.getVehicleId());
            Customer customer = customers.get(quote.getCustomerId());
            if (matches(vehicle, quote.getVehicleNote(), customer, wholeQuery, tokens)) {
                BigDecimal total = quoteItemRepo.findByQuoteId(quote.getId()).stream()
                        .map(QuoteItem::getAmount)
                        .filter(Objects::nonNull)
                        .reduce(BigDecimal.ZERO, BigDecimal::add);
                entries.add(entry(true, quote.getId(), quote.getDate(), quote.getWorkType(), vehicle,
                        quote.getVehicleNote(), customer, total, null, quote.getConvertedToJobId()));
            }
        }

        return entries.stream()
                .sorted(Comparator.comparing(Entry::date, Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(Entry::id, Comparator.reverseOrder()))
                .limit(MAX_RESULTS)
                .toList();
    }

    private Entry entry(boolean quote, Long id, LocalDate date, WorkType workType, Vehicle vehicle, String note,
                         Customer customer, BigDecimal amount, BigDecimal balance, Long convertedToJobId) {
        String customerLabel = null;
        if (customer != null) {
            customerLabel = StringUtils.hasText(customer.getName()) ? customer.getName() : customer.getPhone();
        }
        return new Entry(quote, id, date, workType, customerLabel,
                vehicle != null ? vehicle.getDescription() : note,
                vehicle != null ? vehicle.getPlateNumber() : null,
                amount, balance, convertedToJobId);
    }

    private boolean matches(Vehicle vehicle, String note, Customer customer, String wholeQuery, List<String> tokens) {
        if (wholeQuery.isEmpty()) {
            return true;
        }
        List<String> fields = Stream.of(
                        vehicle != null ? vehicle.getPlateNumber() : null,
                        vehicle != null ? vehicle.getDescription() : note,
                        customer != null ? customer.getName() : null,
                        customer != null ? customer.getPhone() : null)
                .map(HistoryService::normalize)
                .filter(s -> !s.isEmpty())
                .toList();

        // "abc 123" typed for plate ABC123 -- the whole query has to be tried as one piece
        // before it's split into words, or each half could match something unrelated.
        if (fields.stream().anyMatch(f -> f.contains(wholeQuery))) {
            return true;
        }
        return tokens.stream().allMatch(token -> fields.stream().anyMatch(f -> f.contains(token)));
    }

    private static List<String> tokens(String query) {
        if (!StringUtils.hasText(query)) {
            return List.of();
        }
        return Arrays.stream(query.trim().split("\\s+"))
                .map(HistoryService::normalize)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    private static String normalize(String text) {
        return text == null ? "" : text.toUpperCase().replaceAll("[^A-Z0-9]", "");
    }
}
