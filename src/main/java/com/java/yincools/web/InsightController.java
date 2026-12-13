package com.java.yincools.web;

import com.java.yincools.domain.CustomerService;
import com.java.yincools.domain.FollowThroughService;
import com.java.yincools.domain.InsightService;
import com.java.yincools.domain.VehicleService;
import com.java.yincools.domain.model.Quote;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.RequestParam;
import java.time.DayOfWeek;
import java.time.temporal.TemporalAdjusters;
import com.java.yincools.domain.JobService;
import com.java.yincools.domain.model.Job;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

import java.time.LocalDate;
import java.util.List;

@Controller
@RequiredArgsConstructor
public class InsightController {

    private final InsightService insightService;
    private final JobService jobService;
    private final FollowThroughService followThroughService;
    private final CustomerService customerService;
    private final VehicleService vehicleService;

    /** Of the quotes in a range: who went ahead, and how much they've paid. Defaults to this month. */
    @GetMapping("/insights/quotes")
    public String followThrough(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                                @RequestParam(required = false) FollowThroughService.Status status,
                                Model model) {
        LocalDate today = LocalDate.now();
        LocalDate rangeTo = to != null ? to : today;
        LocalDate rangeFrom = from != null ? from : rangeTo.withDayOfMonth(1);
        FollowThroughService.Report report = followThroughService.report(rangeFrom, rangeTo);

        model.addAttribute("report", report);
        model.addAttribute("status", status);
        model.addAttribute("statuses", FollowThroughService.Status.values());
        model.addAttribute("rows", report.rows().stream()
                .filter(r -> status == null || r.status() == status)
                .map(r -> new FollowRow(r, quoteCustomerLabel(r.quote()),
                        vehicleService.labelFor(r.quote().getVehicleId(), r.quote().getVehicleNote())))
                .toList());
        model.addAttribute("ranges", List.of(
                new Range("This week", today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)), today),
                new Range("This month", today.withDayOfMonth(1), today),
                new Range("Last month", today.minusMonths(1).withDayOfMonth(1), today.withDayOfMonth(1).minusDays(1)),
                new Range("Last 3 months", today.minusMonths(3), today)));
        return "follow-through";
    }

    private String quoteCustomerLabel(Quote quote) {
        return quote.getCustomerId() == null ? null
                : customerService.findById(quote.getCustomerId())
                        .map(c -> StringUtils.hasText(c.getName()) ? c.getName() : c.getPhone())
                        .orElse(null);
    }

    public record FollowRow(FollowThroughService.Row row, String customerLabel, String vehicleLabel) {
    }

    public record Range(String label, LocalDate from, LocalDate to) {
    }

    @GetMapping("/insights/week")
    public String thisWeek(Model model) {
        model.addAttribute("summary", insightService.weeklySummary(LocalDate.now()));
        return "this-week";
    }

    @GetMapping("/insights/debtors")
    public String debtors(Model model) {
        List<DebtorRow> debtors = insightService.debtorList().stream()
                .map(job -> new DebtorRow(job, customerLabel(job), jobService.vehicleLabelFor(job)))
                .toList();
        model.addAttribute("debtors", debtors);
        return "debtors";
    }

    private String customerLabel(Job job) {
        return jobService.customerFor(job)
                .map(c -> c.getName() != null && !c.getName().isBlank() ? c.getName() : c.getPhone())
                .orElse(null);
    }

    public record DebtorRow(Job job, String customerLabel, String vehicleLabel) {
    }
}
