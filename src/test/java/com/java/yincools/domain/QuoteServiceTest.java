package com.java.yincools.domain;

import com.java.yincools.domain.model.EntryType;
import com.java.yincools.domain.model.Job;
import com.java.yincools.domain.model.Quote;
import com.java.yincools.domain.model.QuoteItem;
import com.java.yincools.domain.model.WorkType;
import com.java.yincools.persistence.CustomerRepository;
import com.java.yincools.persistence.JobRepository;
import com.java.yincools.persistence.LedgerRepository;
import com.java.yincools.persistence.QuoteItemRepository;
import com.java.yincools.persistence.QuoteRepository;
import com.java.yincools.persistence.VehicleRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
class QuoteServiceTest {

    @Autowired
    private QuoteRepository quoteRepository;

    @Autowired
    private QuoteItemRepository quoteItemRepository;

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private CustomerRepository customerRepository;

    @Autowired
    private VehicleRepository vehicleRepository;

    @Autowired
    private LedgerRepository ledgerRepository;

    private QuoteService quoteService;

    @BeforeEach
    void setUp() {
        LedgerService ledgerService = new LedgerService(ledgerRepository, jobRepository);
        VehicleService vehicleService = new VehicleService(vehicleRepository);
        CustomerService customerService = new CustomerService(customerRepository);
        JobService jobService = new JobService(jobRepository, customerService, ledgerService, vehicleService);
        quoteService = new QuoteService(quoteRepository, quoteItemRepository, customerService, vehicleService, jobService);
    }

    private List<QuotePartLine> lines(Object... nameAmountPairs) {
        return List.of(new QuotePartLine((String) nameAmountPairs[0], new BigDecimal(nameAmountPairs[1].toString())));
    }

    @Test
    void createQuoteNeverWritesALedgerEntry() {
        quoteService.createQuote("Bode", "08010000000", null, "Camry 2010", null, null,
                WorkType.REGAS, lines("Compressor", 20000));

        assertThat(ledgerRepository.findByType(EntryType.CHARGE)).isEmpty();
        assertThat(ledgerRepository.findByType(EntryType.PARTS_COST)).isEmpty();
        assertThat(vehicleRepository.count()).isEqualTo(1);
        assertThat(customerRepository.count()).isEqualTo(1);
    }

    @Test
    void createQuoteForWalkInStoresFreeTextVehicleNote() {
        Quote quote = quoteService.createQuote(null, null, null, null, null, "Blue Corolla",
                WorkType.OTHER, lines("Gas", 5000));

        assertThat(quote.getCustomerId()).isNull();
        assertThat(quote.getVehicleId()).isNull();
        assertThat(quote.getVehicleNote()).isEqualTo("Blue Corolla");
    }

    @Test
    void totalIsTheSumOfItemLines() {
        Quote quote = quoteService.createQuote(null, null, null, null, null, "Corolla",
                WorkType.REGAS, List.of(
                        new QuotePartLine("Compressor", new BigDecimal("18000")),
                        new QuotePartLine("Gas", new BigDecimal("5000")),
                        new QuotePartLine("Labor", new BigDecimal("3000"))));

        assertThat(quoteService.itemsFor(quote.getId())).hasSize(3);
        assertThat(quoteService.totalFor(quote.getId())).isEqualByComparingTo("26000");
    }

    @Test
    void convertToJobChargesTheQuoteTotalButStartsAtZeroPaid() {
        Quote quote = quoteService.createQuote("Ada", "0800000001", null, "Toyota Hilux", null, null,
                WorkType.COMPRESSOR, lines("Compressor", 30000));

        Job job = quoteService.convertToJob(quote.getId());

        // A quote is an estimate -- what's actually paid is a separate
        // decision made after the work is done, never assumed as "paid in full".
        assertThat(job.getCachedCharge()).isEqualByComparingTo("30000");
        assertThat(job.getCachedPaid()).isEqualByComparingTo("0");
        assertThat(job.getCachedBalance()).isEqualByComparingTo("30000");
        assertThat(job.getCustomerId()).isEqualTo(quote.getCustomerId());
        assertThat(job.getVehicleId()).isEqualTo(quote.getVehicleId());

        Quote converted = quoteService.get(quote.getId());
        assertThat(converted.getConvertedToJobId()).isEqualTo(job.getId());
    }

    @Test
    void convertingAnAlreadyConvertedQuoteIsIdempotent() {
        Quote quote = quoteService.createQuote(null, null, null, null, null, "Civic",
                WorkType.FAN, lines("Relay", 4000));

        Job first = quoteService.convertToJob(quote.getId());
        Job second = quoteService.convertToJob(quote.getId());

        assertThat(second.getId()).isEqualTo(first.getId());
        assertThat(jobRepository.count()).isEqualTo(1);
    }

    @Test
    void recentOpenQuotesExcludesConvertedOnes() {
        Quote open = quoteService.createQuote(null, null, null, null, null, "Car A",
                WorkType.OTHER, lines("Hoses", 1000));
        Quote toConvert = quoteService.createQuote(null, null, null, null, null, "Car B",
                WorkType.OTHER, lines("Hoses", 2000));
        quoteService.convertToJob(toConvert.getId());

        var openQuotes = quoteService.recentOpenQuotes();

        assertThat(openQuotes).extracting(Quote::getId).containsExactly(open.getId());
    }

    @Test
    void createQuoteIdempotentRetryWithSameClientIdReturnsTheSameQuoteWithoutDuplicating() {
        Quote first = quoteService.createQuoteIdempotent("client-abc", "Bode", "08010000000",
                null, "Camry 2010", null, null, WorkType.REGAS, lines("Compressor", 20000));

        Quote retry = quoteService.createQuoteIdempotent("client-abc", "Bode", "08010000000",
                null, "Camry 2010", null, null, WorkType.REGAS, lines("Compressor", 20000));

        assertThat(retry.getId()).isEqualTo(first.getId());
        assertThat(quoteRepository.count()).isEqualTo(1);
        assertThat(customerRepository.count()).isEqualTo(1);
        assertThat(vehicleRepository.count()).isEqualTo(1);
        assertThat(quoteItemRepository.findByQuoteId(first.getId())).hasSize(1);
    }

    @Test
    void editQuoteReplacesItemsAndRecomputesTotal() {
        Quote quote = quoteService.createQuote(null, null, null, null, null, "Corolla",
                WorkType.REGAS, lines("Compressor", 20000));

        quoteService.editQuote(quote.getId(), null, null, null, null, null, "Corolla",
                WorkType.REGAS, List.of(
                        new QuotePartLine("Compressor", new BigDecimal("22000")),
                        new QuotePartLine("Gas", new BigDecimal("5000"))));

        assertThat(quoteService.itemsFor(quote.getId())).hasSize(2);
        assertThat(quoteService.totalFor(quote.getId())).isEqualByComparingTo("27000");
    }

    @Test
    void editingAnUnconvertedQuoteStillWritesNoLedgerEntries() {
        Quote quote = quoteService.createQuote(null, null, null, null, null, "Corolla",
                WorkType.REGAS, lines("Compressor", 20000));

        quoteService.editQuote(quote.getId(), null, null, null, null, null, "Corolla",
                WorkType.REGAS, lines("Compressor", 25000));

        assertThat(ledgerRepository.findByType(EntryType.CHARGE)).isEmpty();
    }

    @Test
    void editingAConvertedQuotePushesTheNewTotalOntoTheJobsCharge() {
        Quote quote = quoteService.createQuote("Ada", "0800000001", null, "Toyota Hilux", null, null,
                WorkType.COMPRESSOR, lines("Compressor", 30000));
        Job job = quoteService.convertToJob(quote.getId());

        // Turns out the supplier charged more than expected -- Dad edits the
        // quote after the fact, and the job's charge should follow it.
        quoteService.editQuote(quote.getId(), "Ada", "0800000001", null, "Toyota Hilux", null, null,
                WorkType.COMPRESSOR, lines("Compressor", 35000));

        Job updated = jobRepository.findById(job.getId()).orElseThrow();
        assertThat(updated.getCachedCharge()).isEqualByComparingTo("35000");
        // Paid is untouched by a quote edit -- it's a separate fact about
        // the job, not something the quote ever described.
        assertThat(updated.getCachedPaid()).isEqualByComparingTo("0");
    }

    @Test
    void partSuggestionsReturnsDistinctNamesEverUsed() {
        quoteService.createQuote(null, null, null, null, null, "Car A", WorkType.OTHER,
                List.of(new QuotePartLine("Compressor", new BigDecimal("1000")),
                        new QuotePartLine("Gas", new BigDecimal("500"))));
        quoteService.createQuote(null, null, null, null, null, "Car B", WorkType.OTHER,
                lines("Compressor", 2000));

        assertThat(quoteService.partSuggestions()).containsExactlyInAnyOrder("Compressor", "Gas");
    }

    @Test
    void aLineCarriesItsQuantityAndTheQuoteAddsUpLineTotals() {
        Quote quote = quoteService.createQuote("Bode", "08010000000", null, "Camry", null, null, WorkType.REGAS,
                List.of(QuotePartLine.of("Gas", new BigDecimal("2"), new BigDecimal("15000")),
                        new QuotePartLine("Workmanship", new BigDecimal("10000"))));

        assertThat(quoteService.totalFor(quote.getId())).isEqualByComparingTo("40000");
        QuoteItem gas = quoteItemRepository.findByQuoteId(quote.getId()).stream()
                .filter(i -> i.getPartName().equals("Gas")).findFirst().orElseThrow();
        assertThat(gas.getAmount()).isEqualByComparingTo("30000");
        assertThat(gas.getQty()).isEqualByComparingTo("2");
        assertThat(gas.getPriceEach()).isEqualByComparingTo("15000");
        QuoteItem work = quoteItemRepository.findByQuoteId(quote.getId()).stream()
                .filter(i -> i.getPartName().equals("Workmanship")).findFirst().orElseThrow();
        assertThat(work.getQty()).as("a line without a quantity is one").isEqualByComparingTo("1");
    }

    @Test
    void changingTheQuantityKeepsTheLineAndUpdatesAConvertedJobsCharge() {
        Quote quote = quoteService.createQuote("Bode", "08010000000", null, "Camry", null, null, WorkType.REGAS,
                List.of(QuotePartLine.of("Gas", BigDecimal.ONE, new BigDecimal("15000"))));
        Long gasId = quoteItemRepository.findByQuoteId(quote.getId()).get(0).getId();
        Job job = quoteService.convertToJob(quote.getId());

        quoteService.editQuote(quote.getId(), "Bode", null, quote.getVehicleId(), null, null, null, WorkType.REGAS,
                List.of(QuotePartLine.of("Gas", new BigDecimal("3"), new BigDecimal("15000"))));

        QuoteItem gas = quoteItemRepository.findByQuoteId(quote.getId()).get(0);
        assertThat(gas.getId()).as("same line, so a part bought against it stays linked").isEqualTo(gasId);
        assertThat(gas.getQty()).isEqualByComparingTo("3");
        assertThat(jobRepository.findById(job.getId()).orElseThrow().getCachedCharge()).isEqualByComparingTo("45000");
    }

    @Test
    void linesPostedByTheFormOrAnOlderCachedPageBothRead() throws Exception {
        tools.jackson.databind.ObjectMapper json = new tools.jackson.databind.ObjectMapper();
        List<QuotePartLine> lines = json.readValue(
                "[{\"partName\":\"Gas\",\"quantity\":2,\"amount\":\"30000.00\"},"
                        + "{\"partName\":\"Fan\",\"amount\":\"5000\"}]",
                new tools.jackson.core.type.TypeReference<List<QuotePartLine>>() {
                });

        assertThat(lines.get(0).quantityOrOne()).isEqualByComparingTo("2");
        assertThat(lines.get(0).amount()).isEqualByComparingTo("30000");
        assertThat(lines.get(1).quantityOrOne()).isEqualByComparingTo("1");
        assertThat(lines.get(1).amount()).isEqualByComparingTo("5000");
    }
}
