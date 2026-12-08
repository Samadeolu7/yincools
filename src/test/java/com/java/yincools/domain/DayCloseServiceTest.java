package com.java.yincools.domain;

import com.java.yincools.domain.DayCloseService.Decision;
import com.java.yincools.domain.DayCloseService.ExtraPart;
import com.java.yincools.domain.DayCloseService.Outcome;
import com.java.yincools.domain.DayCloseService.PartCost;
import com.java.yincools.domain.DayCloseService.StartedJob;
import com.java.yincools.domain.model.EntryType;
import com.java.yincools.domain.model.Job;
import com.java.yincools.domain.model.PartPurchase;
import com.java.yincools.domain.model.Quote;
import com.java.yincools.domain.model.QuoteItem;
import com.java.yincools.domain.model.Supplier;
import com.java.yincools.domain.model.UnmatchedPayment;
import com.java.yincools.domain.model.WorkType;
import com.java.yincools.persistence.CustomerRepository;
import com.java.yincools.persistence.DayCloseRepository;
import com.java.yincools.persistence.JobRepository;
import com.java.yincools.persistence.LedgerRepository;
import com.java.yincools.persistence.PartPurchaseRepository;
import com.java.yincools.persistence.QuoteItemRepository;
import com.java.yincools.persistence.QuoteRepository;
import com.java.yincools.persistence.SupplierRepository;
import com.java.yincools.persistence.UnmatchedPaymentRepository;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
class DayCloseServiceTest {

    private static final ZoneId ZONE = ZoneId.systemDefault();

    @Autowired private QuoteRepository quoteRepository;
    @Autowired private QuoteItemRepository quoteItemRepository;
    @Autowired private JobRepository jobRepository;
    @Autowired private CustomerRepository customerRepository;
    @Autowired private VehicleRepository vehicleRepository;
    @Autowired private LedgerRepository ledgerRepository;
    @Autowired private SupplierRepository supplierRepository;
    @Autowired private PartPurchaseRepository purchaseRepository;
    @Autowired private DayCloseRepository dayCloseRepository;
    @Autowired private UnmatchedPaymentRepository unmatchedRepository;

    private LedgerService ledgerService;
    private JobService jobService;
    private SupplierService supplierService;
    private QuoteService quoteService;
    private InsightService insightService;
    private FollowThroughService followThrough;
    private DayCloseService close;
    private LocalDate today;

    @BeforeEach
    void setUp() {
        today = LocalDate.now(ZONE);
        close = serviceAt(today, LocalTime.of(17, 0));
    }

    private DayCloseService serviceAt(LocalDate date, LocalTime time) {
        ledgerService = new LedgerService(ledgerRepository, jobRepository);
        VehicleService vehicleService = new VehicleService(vehicleRepository);
        CustomerService customerService = new CustomerService(customerRepository);
        jobService = new JobService(jobRepository, customerService, ledgerService, vehicleService);
        supplierService = new SupplierService(supplierRepository, ledgerRepository, ledgerService, purchaseRepository, "Ade Parts");
        quoteService = new QuoteService(quoteRepository, quoteItemRepository, customerService, vehicleService, jobService);
        insightService = new InsightService(ledgerRepository, jobRepository);
        followThrough = new FollowThroughService(quoteRepository, quoteItemRepository, jobRepository);
        Clock clock = Clock.fixed(date.atTime(time).atZone(ZONE).toInstant(), ZONE);
        return new DayCloseService(quoteRepository, quoteItemRepository, jobRepository, purchaseRepository,
                dayCloseRepository, quoteService, jobService, supplierService, ledgerService, unmatchedRepository, 16, 9, ZONE, clock);
    }

    // ------------------------------------------------------------ helpers

    private Quote quote(String customer, Object... nameAmountPairs) {
        List<QuotePartLine> lines = new ArrayList<>();
        for (int i = 0; i < nameAmountPairs.length; i += 2) {
            lines.add(new QuotePartLine((String) nameAmountPairs[i], n(((Number) nameAmountPairs[i + 1]).longValue())));
        }
        return quoteService.createQuote(customer, "080" + Math.abs(customer.hashCode()), null, "Camry", null, null,
                WorkType.COMPRESSOR, lines);
    }

    private QuoteItem item(Quote quote, String partName) {
        return quoteItemRepository.findByQuoteId(quote.getId()).stream()
                .filter(i -> i.getPartName().equals(partName)).findFirst().orElseThrow();
    }

    private Job jobFor(Quote quote) {
        return jobRepository.findById(quoteRepository.findById(quote.getId()).orElseThrow().getConvertedToJobId()).orElseThrow();
    }

    private Long supplierId(String name) {
        return supplierRepository.findFirstByNameIgnoreCase(name).map(Supplier::getId).orElseThrow();
    }

    /** Steps 1 and 2 in one go: the customer went ahead at a price, and work started today. */
    private Job acceptAndStart(Quote quote, long agreedPrice) {
        close.recordDecisions(today, List.of(new Decision(quote.getId(), Outcome.YES, n(agreedPrice))));
        Job job = jobFor(quote);
        close.markStarted(today, List.of(job.getId()));
        return jobRepository.findById(job.getId()).orElseThrow();
    }

    private static BigDecimal n(long value) {
        return BigDecimal.valueOf(value);
    }

    // ------------------------------------------------------------ step 1

    @Test
    void yesConvertsAtTheAgreedPriceNotTheQuotedTotal() {
        Quote q = quote("Bode", "Compressor", 60000, "Gas", 15000);

        close.recordDecisions(today, List.of(new Decision(q.getId(), Outcome.YES, n(70000))));

        Job job = jobFor(q);
        assertThat(job.getCachedCharge()).isEqualByComparingTo("70000");
        assertThat(job.getCachedPaid()).isEqualByComparingTo("0");
        assertThat(job.getStartedOn()).as("accepted, not started").isNull();
        assertThat(close.undecidedQuotes(today)).isEmpty();
    }

    @Test
    void noDeclinesAndNotYetKeepsAsking() {
        Quote declined = quote("Bode", "Gas", 15000);
        Quote later = quote("Chidi", "Fan", 10000);

        close.recordDecisions(today, List.of(
                new Decision(declined.getId(), Outcome.NO, null),
                new Decision(later.getId(), Outcome.LATER, null)));

        assertThat(quoteRepository.findById(declined.getId()).orElseThrow().getDeclinedOn()).isEqualTo(today);
        assertThat(close.undecidedQuotes(today)).extracting(Quote::getId).containsExactly(later.getId());
        assertThat(jobRepository.count()).isZero();
    }

    @Test
    void editingALineAfterwardsDoesNotOverwriteTheAgreedPrice() {
        Quote q = quote("Bode", "Compressor", 60000);
        close.recordDecisions(today, List.of(new Decision(q.getId(), Outcome.YES, n(55000))));

        quoteService.editQuote(q.getId(), "Bode", null, q.getVehicleId(), null, null, null, WorkType.COMPRESSOR,
                List.of(new QuotePartLine("Compressor", n(65000))));

        assertThat(jobFor(q).getCachedCharge()).isEqualByComparingTo("55000");
    }

    // ------------------------------------------------------------ step 2

    @Test
    void openJobsAreAcceptedButNotStartedAndNewJobEntriesStartImmediately() {
        Quote a = quote("Bode", "Compressor", 60000);
        Quote b = quote("Chidi", "Gas", 15000);
        close.recordDecisions(today, List.of(
                new Decision(a.getId(), Outcome.YES, null),
                new Decision(b.getId(), Outcome.YES, null)));
        Job direct = jobService.createJob("Funke", "08030000000", null, "Lexus", null, null,
                WorkType.REGAS, n(10000), n(2000), null, n(10000));

        assertThat(direct.getStartedOn()).isEqualTo(direct.getDate());
        assertThat(close.openJobs(today)).extracting(Job::getId).containsExactly(jobFor(a).getId(), jobFor(b).getId());

        close.markStarted(today, List.of(jobFor(a).getId()));

        assertThat(close.openJobs(today)).extracting(Job::getId).containsExactly(jobFor(b).getId());
        assertThat(close.startedJobs(today)).extracting(s -> s.job().getId()).containsExactly(jobFor(a).getId());
    }

    // ------------------------------------------------------------ step 3

    @Test
    void partCostsBecomeTheJobsPartsCostAndWhatWeOweSuppliers() {
        Quote q = quote("Bode", "Compressor", 60000, "Gas", 15000, "Workmanship", 20000);
        Job job = acceptAndStart(q, 90000);

        close.savePartCosts(today, List.of(
                new PartCost(item(q, "Compressor").getId(), n(45000), "Ade Parts"),
                new PartCost(item(q, "Gas").getId(), n(8000), "ade parts"),
                new PartCost(item(q, "Workmanship").getId(), BigDecimal.ZERO, null)));

        assertThat(jobService.partsCostFor(job.getId())).isEqualByComparingTo("53000");
        assertThat(supplierService.owedTo(supplierId("Ade Parts"))).isEqualByComparingTo("53000");
        assertThat(supplierRepository.count()).isEqualTo(1);
        assertThat(insightService.weeklySummary(today).profit()).as("90,000 agreed - 53,000 parts").isEqualByComparingTo("37000");
    }

    @Test
    void reSavingCorrectsInsteadOfDoubleCountingAndBlankClearsAnAnswer() {
        Quote q = quote("Bode", "Compressor", 60000);
        Job job = acceptAndStart(q, 60000);
        Long itemId = item(q, "Compressor").getId();

        close.savePartCosts(today, List.of(new PartCost(itemId, n(45000), "Ade Parts")));
        close.savePartCosts(today, List.of(new PartCost(itemId, n(45000), "Ade Parts")));
        close.savePartCosts(today, List.of(new PartCost(itemId, n(40000), "Lawanson Motors")));

        assertThat(purchaseRepository.count()).isEqualTo(1);
        assertThat(jobService.partsCostFor(job.getId())).isEqualByComparingTo("40000");
        assertThat(supplierService.owedTo(supplierId("Ade Parts"))).isEqualByComparingTo("0");
        assertThat(supplierService.owedTo(supplierId("Lawanson Motors"))).isEqualByComparingTo("40000");

        close.savePartCosts(today, List.of(new PartCost(itemId, null, null)));

        assertThat(purchaseRepository.count()).isZero();
        assertThat(jobService.partsCostFor(job.getId())).isEqualByComparingTo("0");
        assertThat(supplierService.totalOwed()).isEqualByComparingTo("0");
    }

    @Test
    void costsAreOnlyAcceptedForJobsStartedThatDay() {
        Quote q = quote("Bode", "Compressor", 60000);
        close.recordDecisions(today, List.of(new Decision(q.getId(), Outcome.YES, null)));
        // accepted but not started

        close.savePartCosts(today, List.of(new PartCost(item(q, "Compressor").getId(), n(45000), "Ade Parts")));

        assertThat(purchaseRepository.count()).isZero();
    }

    @Test
    void lastTimeHintComesFromThePreviousPurchaseOfThatPart() {
        Quote first = quote("Bode", "Compressor", 60000);
        acceptAndStart(first, 60000);
        close.savePartCosts(today, List.of(new PartCost(item(first, "Compressor").getId(), n(45000), "Ade Parts")));

        Quote second = quote("Chidi", "compressor", 62000);
        Job secondJob = acceptAndStart(second, 62000);

        StartedJob started = close.startedJobs(today).stream()
                .filter(s -> s.job().getId().equals(secondJob.getId())).findFirst().orElseThrow();
        assertThat(started.quotedParts().get(0).lastCost()).isEqualByComparingTo("45000");
        assertThat(started.quotedParts().get(0).lastSupplierName()).isEqualTo("Ade Parts");
    }

    // ------------------------------------------------------------ step 4

    @Test
    void extraPartsAddToTheJobAndTheSupplierAndCanBeEditedOrRemoved() {
        Quote q = quote("Bode", "Compressor", 60000);
        Job job = acceptAndStart(q, 60000);
        close.savePartCosts(today, List.of(new PartCost(item(q, "Compressor").getId(), n(45000), "Ade Parts")));

        close.saveExtras(today, List.of(
                new ExtraPart(null, job.getId(), "O-rings", n(1500), "Ade Parts", false),
                new ExtraPart(null, job.getId(), "Relay", n(3000), null, false),
                new ExtraPart(null, job.getId(), "", null, null, false)));

        assertThat(jobService.partsCostFor(job.getId())).isEqualByComparingTo("49500");
        assertThat(supplierService.owedTo(supplierId("Ade Parts"))).isEqualByComparingTo("46500");
        assertThat(close.startedJobs(today).get(0).extras()).hasSize(2);

        PartPurchase oRings = close.startedJobs(today).get(0).extras().get(0);
        close.saveExtras(today, List.of(new ExtraPart(oRings.getId(), job.getId(), "O-rings", n(2000), "Ade Parts", false)));
        assertThat(supplierService.owedTo(supplierId("Ade Parts"))).isEqualByComparingTo("47000");

        close.saveExtras(today, List.of(new ExtraPart(oRings.getId(), job.getId(), "O-rings", n(2000), "Ade Parts", true)));
        assertThat(jobService.partsCostFor(job.getId())).isEqualByComparingTo("48000");
        assertThat(supplierService.owedTo(supplierId("Ade Parts"))).isEqualByComparingTo("45000");
    }

    @Test
    void aBoughtPartWhoseQuoteLineIsEditedAwayShowsAsAnExtra() {
        Quote q = quote("Bode", "Compressor", 60000, "Gas", 15000);
        Job job = acceptAndStart(q, 75000);
        close.savePartCosts(today, List.of(new PartCost(item(q, "Gas").getId(), n(8000), "Ade Parts")));

        quoteService.editQuote(q.getId(), "Bode", null, q.getVehicleId(), null, null, null, WorkType.COMPRESSOR,
                List.of(new QuotePartLine("Compressor", n(60000))));

        StartedJob started = close.startedJobs(today).get(0);
        assertThat(started.quotedParts()).hasSize(1);
        assertThat(started.extras()).extracting(PartPurchase::getPartName).containsExactly("Gas");
        assertThat(jobService.partsCostFor(job.getId())).isEqualByComparingTo("8000");
    }

    // ------------------------------------------------------------ step 5

    @Test
    void supplierDayListsWhatWasBoughtAndPaymentsAreADailyTotal() {
        Quote q = quote("Bode", "Compressor", 60000, "Gas", 15000);
        acceptAndStart(q, 75000);
        close.savePartCosts(today, List.of(
                new PartCost(item(q, "Compressor").getId(), n(45000), "Ade Parts"),
                new PartCost(item(q, "Gas").getId(), n(8000), "Ade Parts")));
        Long ade = supplierId("Ade Parts");

        assertThat(close.supplierDays(today)).singleElement()
                .satisfies(d -> assertThat(d.bought()).isEqualByComparingTo("53000"));

        close.recordSupplierPayments(today, Map.of(ade, n(20000)));
        close.recordSupplierPayments(today, Map.of(ade, n(30000)));

        assertThat(supplierService.owedTo(ade)).isEqualByComparingTo("23000");
        assertThat(supplierService.statement(ade)).singleElement().satisfies(day -> {
            assertThat(day.bought()).isEqualByComparingTo("53000");
            assertThat(day.paid()).isEqualByComparingTo("30000");
            assertThat(day.parts()).hasSize(2);
        });
        assertThat(ledgerRepository.findByType(EntryType.SUPPLIER_PAYMENT)).hasSize(2);
    }

    // ------------------------------------------------------------ banner

    @Test
    void bannerRunsFrom4pmUntil9amNextMorningAndStopsOnceFinished() {
        quote("Bode", "Compressor", 60000);

        assertThat(serviceAt(today, LocalTime.of(15, 59)).bannerText()).isNull();
        assertThat(serviceAt(today, LocalTime.of(16, 0)).bannerText()).contains("today");
        DayCloseService nextMorning = serviceAt(today.plusDays(1), LocalTime.of(8, 59));
        assertThat(nextMorning.bannerText()).contains("yesterday");
        assertThat(nextMorning.dayBeingAsked()).isEqualTo(today);
        assertThat(serviceAt(today.plusDays(1), LocalTime.of(9, 0)).bannerText()).isNull();

        close.finish(today);
        assertThat(serviceAt(today, LocalTime.of(18, 0)).bannerText()).isNull();
    }

    @Test
    void bannerStaysQuietOnADayWithNothingToAsk() {
        assertThat(close.bannerText()).isNull();
    }

    @Test
    void bannerAsksAboutMoneyPutAsideEvenOnAnOtherwiseQuietDay() {
        UnmatchedPayment parked = new UnmatchedPayment();
        parked.setAmount(n(20000));
        parked.setReceivedOn(today);
        unmatchedRepository.save(parked);

        assertThat(close.bannerText()).endsWith("and 1 payment to match");

        parked.setDismissed(true);
        unmatchedRepository.save(parked);
        assertThat(close.bannerText()).isNull();
    }

    @Test
    void bannerIgnoresADayWithOnlyNewJobEntries() {
        // Jobs typed straight into New Job start immediately but have no quoted parts to ask about.
        jobService.createJob("Funke", "08030000000", null, "Lexus", null, null,
                WorkType.REGAS, n(10000), n(2000), null, n(10000));

        assertThat(close.bannerText()).isNull();
    }

    // ------------------------------------------------------------ closing a past day

    /** A quote from yesterday, accepted and started yesterday -- closed off this morning. */
    private Job acceptedAndStartedYesterday(DayCloseService morning, LocalDate yesterday) {
        Quote q = quote("Bode", "Compressor", 60000);
        Quote saved = quoteRepository.findById(q.getId()).orElseThrow();
        saved.setDate(yesterday);
        quoteRepository.save(saved);
        morning.recordDecisions(yesterday, List.of(new Decision(q.getId(), Outcome.YES, n(80000))));
        Job job = jobFor(q);
        morning.markStarted(yesterday, List.of(job.getId()));
        return job;
    }

    @Test
    void partsBoughtYesterdayAreDatedYesterdayEvenWhenClosedThisMorning() {
        LocalDate yesterday = today.minusDays(1);
        DayCloseService morning = serviceAt(today, LocalTime.of(8, 0));
        Job job = acceptedAndStartedYesterday(morning, yesterday);
        Quote q = quoteRepository.findFirstByConvertedToJobId(job.getId()).orElseThrow();

        morning.savePartCosts(yesterday, List.of(new PartCost(item(q, "Compressor").getId(), n(45000), "Ade Parts")));

        assertThat(ledgerRepository.findByJobIdAndType(job.getId(), EntryType.PARTS_COST))
                .extracting(e -> e.getDate()).containsOnly(yesterday);
        assertThat(ledgerRepository.findByTypeAndSupplierIdAndDate(EntryType.SUPPLIER_PURCHASE,
                supplierId("Ade Parts"), yesterday)).isNotEmpty();
    }

    @Test
    void closingYesterdayDoesNotOfferJobsAcceptedFromTodaysQuotes() {
        LocalDate yesterday = today.minusDays(1);
        DayCloseService morning = serviceAt(today, LocalTime.of(8, 0));
        Quote todays = quote("Chidi", "Gas", 15000);
        morning.recordDecisions(today, List.of(new Decision(todays.getId(), Outcome.YES, null)));
        Job job = jobFor(todays);

        assertThat(morning.openJobs(yesterday)).isEmpty();
        morning.markStarted(yesterday, List.of(job.getId()));
        assertThat(jobRepository.findById(job.getId()).orElseThrow().getStartedOn())
                .as("can't be started before its quote existed").isNull();
        assertThat(morning.openJobs(today)).extracting(Job::getId).containsExactly(job.getId());
    }

    // ------------------------------------------------------------ follow-through

    @Test
    void followThroughSeparatesNoAnswerFromSaidNoAndShowsPayments() {
        Quote waiting = quote("Ade", "Gas", 15000);
        Quote declined = quote("Bode", "Fan", 10000);
        Quote unpaid = quote("Chidi", "Compressor", 60000);
        Quote partPaid = quote("Dayo", "Condenser", 40000);
        Quote paid = quote("Emeka", "Relay", 5000);

        close.recordDecisions(today, List.of(
                new Decision(declined.getId(), Outcome.NO, null),
                new Decision(unpaid.getId(), Outcome.YES, n(55000)),
                new Decision(partPaid.getId(), Outcome.YES, null),
                new Decision(paid.getId(), Outcome.YES, null)));
        jobService.recordPayment(jobFor(partPaid).getId(), n(25000));
        jobService.recordPayment(jobFor(paid).getId(), n(5000));

        FollowThroughService.Report report = followThrough.report(today, today);

        assertThat(report.quoteCount()).isEqualTo(5);
        assertThat(report.wentAhead()).isEqualTo(3);
        assertThat(report.wentAheadPercent()).isEqualTo(60);
        assertThat(report.count(FollowThroughService.Status.WAITING)).isEqualTo(1);
        assertThat(report.count(FollowThroughService.Status.NOT_TAKEN)).isEqualTo(1);
        assertThat(report.stillWaiting()).isEqualByComparingTo("15000");
        assertThat(report.quotedButNotTaken()).isEqualByComparingTo("10000");
        assertThat(report.totalCharged()).isEqualByComparingTo("100000");
        assertThat(report.totalPaid()).isEqualByComparingTo("30000");
        assertThat(report.totalOutstanding()).isEqualByComparingTo("70000");
    }
}
