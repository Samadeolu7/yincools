package com.java.yincools.domain;

import com.java.yincools.domain.CostCheckService.CostAnswer;
import com.java.yincools.domain.model.EntryType;
import com.java.yincools.domain.model.Job;
import com.java.yincools.domain.model.Quote;
import com.java.yincools.domain.model.QuoteItem;
import com.java.yincools.domain.model.Supplier;
import com.java.yincools.domain.model.WorkType;
import com.java.yincools.persistence.CustomerRepository;
import com.java.yincools.persistence.JobRepository;
import com.java.yincools.persistence.LedgerRepository;
import com.java.yincools.persistence.QuoteItemRepository;
import com.java.yincools.persistence.QuoteRepository;
import com.java.yincools.persistence.SupplierRepository;
import com.java.yincools.persistence.VehicleRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
class CostCheckServiceTest {

    private static final ZoneId ZONE = ZoneId.systemDefault();

    @Autowired private QuoteRepository quoteRepository;
    @Autowired private QuoteItemRepository quoteItemRepository;
    @Autowired private JobRepository jobRepository;
    @Autowired private CustomerRepository customerRepository;
    @Autowired private VehicleRepository vehicleRepository;
    @Autowired private LedgerRepository ledgerRepository;
    @Autowired private SupplierRepository supplierRepository;

    private LedgerService ledgerService;
    private JobService jobService;
    private SupplierService supplierService;
    private QuoteService quoteService;
    private CostCheckService costCheck;
    private InsightService insightService;
    private FollowThroughService followThrough;

    @BeforeEach
    void setUp() {
        costCheck = serviceAt(LocalDate.now(ZONE), LocalTime.of(17, 0));
        insightService = new InsightService(ledgerRepository, jobRepository);
        followThrough = new FollowThroughService(quoteRepository, quoteItemRepository, jobRepository);
    }

    /** Rebuilds the whole service graph with the cost check's clock fixed at the given moment. */
    private CostCheckService serviceAt(LocalDate date, LocalTime time) {
        ledgerService = new LedgerService(ledgerRepository, jobRepository);
        VehicleService vehicleService = new VehicleService(vehicleRepository);
        CustomerService customerService = new CustomerService(customerRepository);
        jobService = new JobService(jobRepository, customerService, ledgerService, vehicleService);
        supplierService = new SupplierService(supplierRepository, ledgerRepository, ledgerService, "Ade Parts");
        Clock clock = Clock.fixed(date.atTime(time).atZone(ZONE).toInstant(), ZONE);
        CostCheckService service = new CostCheckService(quoteItemRepository, quoteRepository, ledgerRepository,
                ledgerService, supplierService, jobService, 16, 9, ZONE, clock);
        quoteService = new QuoteService(quoteRepository, quoteItemRepository, customerService, vehicleService,
                jobService, service);
        return service;
    }

    private Quote quote(Object... nameAmountPairs) {
        List<QuotePartLine> lines = new java.util.ArrayList<>();
        for (int i = 0; i < nameAmountPairs.length; i += 2) {
            lines.add(new QuotePartLine((String) nameAmountPairs[i], new BigDecimal(nameAmountPairs[i + 1].toString())));
        }
        return quoteService.createQuote("Bode", "08010000000", null, "Camry 2010", null, null, WorkType.COMPRESSOR, lines);
    }

    private QuoteItem item(Quote quote, String partName) {
        return quoteItemRepository.findByQuoteId(quote.getId()).stream()
                .filter(i -> i.getPartName().equals(partName)).findFirst().orElseThrow();
    }

    private Long supplierId(String name) {
        return supplierRepository.findFirstByNameIgnoreCase(name).map(Supplier::getId).orElseThrow();
    }

    private static BigDecimal n(long value) {
        return BigDecimal.valueOf(value);
    }

    @Test
    void answeringCreatesTheSupplierAndWhatWeOweThem() {
        Quote q = quote("Compressor", 60000, "Gas", 15000);
        LocalDate today = q.getDate();

        costCheck.recordAnswers(today, List.of(
                new CostAnswer(item(q, "Compressor").getId(), n(45000), "Ade Parts"),
                new CostAnswer(item(q, "Gas").getId(), n(8000), "  ade parts ")));

        assertThat(supplierRepository.count()).isEqualTo(1);
        assertThat(supplierService.owedTo(supplierId("Ade Parts"))).isEqualByComparingTo("53000");
        assertThat(item(q, "Compressor").getActualCost()).isEqualByComparingTo("45000");

        CostCheckService.DaySummary summary = costCheck.summaryFor(today);
        assertThat(summary.complete()).isTrue();
        assertThat(summary.margin()).isEqualByComparingTo("22000");
    }

    @Test
    void anUnconvertedQuoteNeverTouchesProfit() {
        Quote q = quote("Compressor", 60000);
        costCheck.recordAnswers(q.getDate(), List.of(new CostAnswer(item(q, "Compressor").getId(), n(45000), "Ade Parts")));

        assertThat(ledgerRepository.findByType(EntryType.PARTS_COST)).isEmpty();
        assertThat(insightService.weeklySummary(q.getDate()).profit()).isEqualByComparingTo("0");
    }

    @Test
    void blankCostStaysUnansweredButZeroIsAnAnswer() {
        Quote q = quote("Compressor", 60000, "Workmanship", 20000);
        costCheck.recordAnswers(q.getDate(), List.of(
                new CostAnswer(item(q, "Compressor").getId(), null, "Ade Parts"),
                new CostAnswer(item(q, "Workmanship").getId(), BigDecimal.ZERO, null)));

        assertThat(item(q, "Compressor").getActualCost()).isNull();
        assertThat(item(q, "Workmanship").getActualCost()).isEqualByComparingTo("0");
        assertThat(supplierRepository.count()).isZero();
        assertThat(costCheck.summaryFor(q.getDate()).answered()).isEqualTo(1);
    }

    @Test
    void reAnsweringCorrectsTheDebtAndMovingSupplierMovesIt() {
        Quote q = quote("Compressor", 60000);
        Long itemId = item(q, "Compressor").getId();

        costCheck.recordAnswers(q.getDate(), List.of(new CostAnswer(itemId, n(45000), "Ade Parts")));
        costCheck.recordAnswers(q.getDate(), List.of(new CostAnswer(itemId, n(40000), "Ade Parts")));
        assertThat(supplierService.owedTo(supplierId("Ade Parts"))).isEqualByComparingTo("40000");

        costCheck.recordAnswers(q.getDate(), List.of(new CostAnswer(itemId, n(40000), "Lawanson Motors")));
        assertThat(supplierService.owedTo(supplierId("Ade Parts"))).isEqualByComparingTo("0");
        assertThat(supplierService.owedTo(supplierId("Lawanson Motors"))).isEqualByComparingTo("40000");
        assertThat(supplierService.totalOwed()).isEqualByComparingTo("40000");

        // Saving the same answers again writes nothing new.
        int rowsBefore = ledgerRepository.findBySupplierIdIsNotNull().size();
        costCheck.recordAnswers(q.getDate(), List.of(new CostAnswer(itemId, n(40000), "Lawanson Motors")));
        assertThat(ledgerRepository.findBySupplierIdIsNotNull()).hasSize(rowsBefore);
    }

    @Test
    void paymentIsATotalPerDaySoReEnteringCorrectsInsteadOfDoubling() {
        Quote q = quote("Compressor", 60000);
        costCheck.recordAnswers(q.getDate(), List.of(new CostAnswer(item(q, "Compressor").getId(), n(45000), "Ade Parts")));
        Long ade = supplierId("Ade Parts");

        supplierService.recordPaymentTotal(ade, q.getDate(), n(20000));
        supplierService.recordPaymentTotal(ade, q.getDate(), n(25000));
        assertThat(supplierService.owedTo(ade)).isEqualByComparingTo("20000");

        supplierService.recordPaymentTotal(ade, q.getDate().plusDays(3), n(20000));
        assertThat(supplierService.owedTo(ade)).isEqualByComparingTo("0");
        assertThat(supplierService.statement(ade)).hasSize(3);
    }

    @Test
    void costsOnAConvertedQuoteBecomeTheJobsPartsCost() {
        Quote q = quote("Compressor", 60000, "Gas", 15000);
        Job job = quoteService.convertToJob(q.getId());

        costCheck.recordAnswers(q.getDate(), List.of(
                new CostAnswer(item(q, "Compressor").getId(), n(45000), "Ade Parts"),
                new CostAnswer(item(q, "Gas").getId(), n(8000), null)));

        assertThat(jobService.partsCostFor(job.getId())).isEqualByComparingTo("53000");
        assertThat(insightService.weeklySummary(q.getDate()).profit()).isEqualByComparingTo("22000");
        // Only the supplier-bought part is owed to anyone; the gas came from own stock.
        assertThat(supplierService.owedTo(supplierId("Ade Parts"))).isEqualByComparingTo("45000");
    }

    @Test
    void costsAnsweredBeforeConversionCarryIntoTheNewJob() {
        Quote q = quote("Compressor", 60000);
        costCheck.recordAnswers(q.getDate(), List.of(new CostAnswer(item(q, "Compressor").getId(), n(45000), "Ade Parts")));

        Job job = quoteService.convertToJob(q.getId());

        assertThat(jobService.partsCostFor(job.getId())).isEqualByComparingTo("45000");
    }

    @Test
    void editingTheQuoteKeepsAnswersAndDropsRemovedLinesFromTheDebt() {
        Quote q = quote("Compressor", 60000, "Gas", 15000);
        costCheck.recordAnswers(q.getDate(), List.of(
                new CostAnswer(item(q, "Compressor").getId(), n(45000), "Ade Parts"),
                new CostAnswer(item(q, "Gas").getId(), n(8000), "Gas Man")));

        quoteService.editQuote(q.getId(), "Bode", "08010000000", q.getVehicleId(), null, null, null,
                WorkType.COMPRESSOR, List.of(new QuotePartLine("Compressor", n(65000))));

        QuoteItem compressor = item(q, "Compressor");
        assertThat(compressor.getAmount()).isEqualByComparingTo("65000");
        assertThat(compressor.getActualCost()).isEqualByComparingTo("45000");
        assertThat(supplierService.owedTo(supplierId("Ade Parts"))).isEqualByComparingTo("45000");
        assertThat(supplierService.owedTo(supplierId("Gas Man"))).isEqualByComparingTo("0");
    }

    @Test
    void answersForAnotherDayAreIgnored() {
        Quote q = quote("Compressor", 60000);
        costCheck.recordAnswers(q.getDate().minusDays(1),
                List.of(new CostAnswer(item(q, "Compressor").getId(), n(45000), "Ade Parts")));

        assertThat(item(q, "Compressor").getActualCost()).isNull();
    }

    @Test
    void bannerAsksAboutTodayFrom4pmAndYesterdayUntil9am() {
        Quote q = quote("Compressor", 60000, "Gas", 15000);
        LocalDate day = q.getDate();

        assertThat(serviceAt(day, LocalTime.of(15, 59)).bannerText()).isNull();
        assertThat(serviceAt(day, LocalTime.of(16, 0)).bannerText()).contains("2 parts").contains("today");
        assertThat(serviceAt(day.plusDays(1), LocalTime.of(8, 59)).bannerText()).contains("yesterday");
        assertThat(serviceAt(day.plusDays(1), LocalTime.of(8, 59)).dayBeingAsked()).isEqualTo(day);
        assertThat(serviceAt(day.plusDays(1), LocalTime.of(9, 0)).bannerText()).isNull();

        CostCheckService evening = serviceAt(day, LocalTime.of(18, 0));
        evening.recordAnswers(day, List.of(
                new CostAnswer(item(q, "Compressor").getId(), n(45000), "Ade Parts"),
                new CostAnswer(item(q, "Gas").getId(), n(8000), "Ade Parts")));
        assertThat(evening.bannerText()).isNull();
    }

    @Test
    void lastTimeHintComesFromTheMostRecentAnswerForThatPart() {
        Quote first = quote("Compressor", 60000);
        costCheck.recordAnswers(first.getDate(), List.of(new CostAnswer(item(first, "Compressor").getId(), n(45000), "Ade Parts")));
        Quote second = quote("compressor", 62000);

        CostCheckService.Line line = costCheck.linesFor(second.getDate()).stream()
                .filter(g -> g.quote().getId().equals(second.getId()))
                .findFirst().orElseThrow().lines().get(0);
        assertThat(line.lastCost()).isEqualByComparingTo("45000");
        assertThat(line.lastSupplierName()).isEqualTo("Ade Parts");
    }

    @Test
    void followThroughShowsWhoWentAheadAndWhatTheyPaid() {
        Quote notTaken = quote("Gas", 15000);
        Quote unpaid = quote("Compressor", 60000);
        Quote partPaid = quote("Condenser", 40000);
        Quote paid = quote("Fan", 10000);

        quoteService.convertToJob(unpaid.getId());
        jobService.recordPayment(quoteService.convertToJob(partPaid.getId()).getId(), n(25000));
        jobService.recordPayment(quoteService.convertToJob(paid.getId()).getId(), n(10000));

        FollowThroughService.Report report = followThrough.report(notTaken.getDate(), notTaken.getDate());

        assertThat(report.quoteCount()).isEqualTo(4);
        assertThat(report.wentAhead()).isEqualTo(3);
        assertThat(report.wentAheadPercent()).isEqualTo(75);
        assertThat(report.quotedButNotTaken()).isEqualByComparingTo("15000");
        assertThat(report.totalPaid()).isEqualByComparingTo("35000");
        assertThat(report.totalOutstanding()).isEqualByComparingTo("75000");
        assertThat(report.count(FollowThroughService.Status.NOT_TAKEN)).isEqualTo(1);
        assertThat(report.count(FollowThroughService.Status.UNPAID)).isEqualTo(1);
        assertThat(report.count(FollowThroughService.Status.PART_PAID)).isEqualTo(1);
        assertThat(report.count(FollowThroughService.Status.PAID)).isEqualTo(1);
    }
}
