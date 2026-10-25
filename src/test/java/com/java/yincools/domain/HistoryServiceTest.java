package com.java.yincools.domain;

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
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
class HistoryServiceTest {

    @Autowired
    private LedgerRepository ledgerRepository;
    @Autowired
    private JobRepository jobRepository;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private VehicleRepository vehicleRepository;

    @Autowired
    private QuoteRepository quoteRepository;
    @Autowired
    private QuoteItemRepository quoteItemRepository;

    private JobService jobService;
    private HistoryService historyService;

    @BeforeEach
    void setUp() {
        LedgerService ledgerService = new LedgerService(ledgerRepository, jobRepository);
        jobService = new JobService(jobRepository, new CustomerService(customerRepository), ledgerService,
                new VehicleService(vehicleRepository));
        historyService = new HistoryService(jobRepository, quoteRepository, quoteItemRepository, vehicleRepository, customerRepository);
    }

    private Job job(String name, String phone, String description, String plate, String walkInNote) {
        BigDecimal amount = new BigDecimal("10000");
        return jobService.createJob(name, phone, null, description, plate, walkInNote,
                WorkType.REGAS, amount, BigDecimal.ZERO, null, amount);
    }

    private List<Long> ids(String query, LocalDate from, LocalDate to) {
        return historyService.search(query, from, to).stream().map(e -> e.id()).toList();
    }

    @Test
    void findsPlateStoredInPlateFieldRegardlessOfFormatting() {
        Job j = job("Ade", "08031112222", "Toyota Camry", "ABC-123-XY", null);
        job("Bola", "08033334444", "Honda Accord", "KJA999AA", null);

        assertThat(ids("abc 123 xy", null, null)).containsExactly(j.getId());
        assertThat(ids("ABC123XY", null, null)).containsExactly(j.getId());
    }

    @Test
    void findsPlateTypedIntoTheCarDescription() {
        Job j = job("Ade", "08031112222", "Toyota Camry (ABC123)", null, null);
        job("Bola", "08033334444", "Honda Accord", "KJA999AA", null);

        assertThat(ids("abc-123", null, null)).containsExactly(j.getId());
    }

    @Test
    void findsPlateInWalkInNote() {
        Job j = job(null, null, null, null, "Corolla (LSR456)");

        assertThat(ids("lsr 456", null, null)).containsExactly(j.getId());
    }

    @Test
    void multiWordQueryMatchesAcrossCarAndCustomer() {
        Job j = job("Ade", "08031112222", "Toyota Camry", "ABC123", null);
        job("Bola", "08033334444", "Toyota Camry", "KJA999AA", null);

        assertThat(ids("camry ade", null, null)).containsExactly(j.getId());
    }

    @Test
    void dateRangeIsInclusiveAndBlankQueryReturnsEverythingNewestFirst() {
        Job older = job(null, null, null, null, "Car A");
        older.setDate(LocalDate.of(2026, 1, 10));
        jobRepository.save(older);
        Job newer = job(null, null, null, null, "Car B");
        newer.setDate(LocalDate.of(2026, 2, 10));
        jobRepository.save(newer);

        assertThat(ids("", null, null)).containsExactly(newer.getId(), older.getId());
        assertThat(ids(null, LocalDate.of(2026, 1, 10), LocalDate.of(2026, 1, 10))).containsExactly(older.getId());
        assertThat(ids(null, LocalDate.of(2026, 2, 1), null)).containsExactly(newer.getId());
        // reversed range is tolerated
        assertThat(ids(null, LocalDate.of(2026, 2, 10), LocalDate.of(2026, 1, 10))).hasSize(2);
    }

    @Test
    void internationalPhoneFormatFindsLocallyStoredNumber() {
        Job j = job("Ade", "08031112222", "Toyota Camry", null, null);

        assertThat(ids("+234 803 111 2222", null, null)).containsExactly(j.getId());
    }

    @Test
    void plateWithDigitsDoesNotMatchOnTheDigitsAlone() {
        Job j = job("Ade", "08031112222", "Toyota Camry", "ABC123", null);
        job("Bola", "08033123444", "Honda Accord", "KJA123AA", null);

        assertThat(ids("abc 123", null, null)).containsExactly(j.getId());
    }

    @Test
    void quotesAreSearchedAndTotalledAlongsideJobs() {
        Job j = job("Ade", "08031112222", "Toyota Camry", "ABC123", null);
        Quote q = new Quote();
        q.setVehicleNote("Camry (ABC123)");
        q.setWorkType(WorkType.REGAS);
        q.setDate(LocalDate.now());
        q = quoteRepository.save(q);
        QuoteItem item = new QuoteItem();
        item.setQuoteId(q.getId());
        item.setPartName("Gas");
        item.setAmount(new BigDecimal("7500"));
        quoteItemRepository.save(item);

        var results = historyService.search("abc123", null, null);

        assertThat(results).hasSize(2);
        var quoteEntry = results.stream().filter(e -> e.quote()).findFirst().orElseThrow();
        assertThat(quoteEntry.id()).isEqualTo(q.getId());
        assertThat(quoteEntry.amount()).isEqualByComparingTo("7500");
        assertThat(quoteEntry.url()).isEqualTo("/quotes/" + q.getId());
        assertThat(results.stream().filter(e -> !e.quote()).findFirst().orElseThrow().id()).isEqualTo(j.getId());
    }
}
