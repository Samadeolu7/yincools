package com.java.yincools.web;

import com.java.yincools.domain.CustomerService;
import com.java.yincools.domain.DayCloseService;
import com.java.yincools.domain.DayCloseService.Decision;
import com.java.yincools.domain.DayCloseService.ExtraPart;
import com.java.yincools.domain.DayCloseService.Outcome;
import com.java.yincools.domain.DayCloseService.PartCost;
import com.java.yincools.domain.JobService;
import com.java.yincools.domain.QuoteService;
import com.java.yincools.domain.SupplierService;
import com.java.yincools.domain.VehicleService;
import com.java.yincools.domain.model.Job;
import com.java.yincools.domain.model.Quote;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The end-of-day close, one step per screen (see DayCloseService for the
 * steps). Each step saves and moves on; every step can be skipped, and
 * coming back to a step shows what's already been answered.
 */
@Controller
@RequestMapping("/close")
@RequiredArgsConstructor
public class DayCloseController {

    static final int STEPS = 5;

    private final DayCloseService dayCloseService;
    private final QuoteService quoteService;
    private final JobService jobService;
    private final CustomerService customerService;
    private final VehicleService vehicleService;
    private final SupplierService supplierService;

    @GetMapping
    public String show(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                       @RequestParam(defaultValue = "1") String step,
                       Model model) {
        LocalDate day = date != null ? date : defaultDay();
        model.addAttribute("day", day);
        model.addAttribute("today", dayCloseService.today());
        model.addAttribute("isToday", day.equals(dayCloseService.today()));
        model.addAttribute("steps", STEPS);
        model.addAttribute("finished", dayCloseService.isFinished(day));

        if ("done".equals(step)) {
            model.addAttribute("step", "done");
            model.addAttribute("started", startedRows(day));
            model.addAttribute("supplierDays", dayCloseService.supplierDays(day));
            return "close";
        }
        int n = Math.max(1, Math.min(STEPS, parseStep(step)));
        model.addAttribute("step", String.valueOf(n));
        model.addAttribute("stepNumber", n);

        switch (n) {
            case 1 -> model.addAttribute("quotes", dayCloseService.undecidedQuotes(day).stream()
                    .map(q -> new QuoteRow(q, quoteService.totalFor(q.getId()), label(q.getCustomerId(),
                            vehicleService.labelFor(q.getVehicleId(), q.getVehicleNote()))))
                    .toList());
            case 2 -> {
                model.addAttribute("openJobs", dayCloseService.openJobs(day).stream()
                        .map(j -> new JobRow(j, jobLabel(j))).toList());
                model.addAttribute("startedCount", dayCloseService.startedJobs(day).size());
            }
            case 3, 4 -> {
                model.addAttribute("started", startedRows(day));
                model.addAttribute("suppliers", supplierService.nameSuggestions());
            }
            case 5 -> {
                model.addAttribute("supplierDays", dayCloseService.supplierDays(day));
                model.addAttribute("noSupplierParts", dayCloseService.noSupplierParts(day));
            }
            default -> {
            }
        }
        return "close";
    }

    @PostMapping("/1")
    public String saveDecisions(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                                @RequestParam Map<String, String> params) {
        List<Decision> decisions = new ArrayList<>();
        params.forEach((key, value) -> {
            if (key.startsWith("outcome_")) {
                Long quoteId = Long.valueOf(key.substring("outcome_".length()));
                Outcome outcome = Outcome.valueOf(value);
                decisions.add(new Decision(quoteId, outcome, Amounts.parse(params.get("price_" + quoteId))));
            }
        });
        dayCloseService.recordDecisions(date, decisions);
        return next(date, 2);
    }

    @PostMapping("/2")
    public String saveStarted(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                              @RequestParam(name = "started", required = false) List<Long> started) {
        if (started != null) {
            dayCloseService.markStarted(date, started);
        }
        return next(date, 3);
    }

    @PostMapping("/3")
    public String savePartCosts(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                                @RequestParam(name = "itemId", required = false) List<Long> itemIds,
                                @RequestParam(name = "cost", required = false) List<String> costs,
                                @RequestParam(name = "supplier", required = false) List<String> suppliers) {
        List<PartCost> answers = new ArrayList<>();
        if (itemIds != null) {
            for (int i = 0; i < itemIds.size(); i++) {
                answers.add(new PartCost(itemIds.get(i), Amounts.parse(Amounts.at(costs, i)), Amounts.at(suppliers, i)));
            }
        }
        dayCloseService.savePartCosts(date, answers);
        return next(date, 4);
    }

    @PostMapping("/4")
    public String saveExtras(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                             @RequestParam(name = "extraId", required = false) List<String> ids,
                             @RequestParam(name = "extraJob", required = false) List<String> jobs,
                             @RequestParam(name = "extraPart", required = false) List<String> parts,
                             @RequestParam(name = "extraCost", required = false) List<String> costs,
                             @RequestParam(name = "extraSupplier", required = false) List<String> suppliers,
                             @RequestParam(name = "removeId", required = false) List<Long> removeIds,
                             @RequestParam(defaultValue = "next") String then) {
        Set<Long> remove = removeIds == null ? Set.of() : new HashSet<>(removeIds);
        List<ExtraPart> extras = new ArrayList<>();
        int rows = ids == null ? 0 : ids.size();
        for (int i = 0; i < rows; i++) {
            Long id = StringUtils.hasText(ids.get(i)) ? Long.valueOf(ids.get(i)) : null;
            String job = Amounts.at(jobs, i);
            extras.add(new ExtraPart(id, StringUtils.hasText(job) ? Long.valueOf(job) : null,
                    Amounts.at(parts, i), Amounts.parse(Amounts.at(costs, i)), Amounts.at(suppliers, i),
                    id != null && remove.contains(id)));
        }
        dayCloseService.saveExtras(date, extras);
        return "more".equals(then) ? "redirect:/close?date=" + date + "&step=4" : next(date, 5);
    }

    @PostMapping("/5")
    public String savePayments(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                               @RequestParam(name = "paySupplierId", required = false) List<Long> supplierIds,
                               @RequestParam(name = "paid", required = false) List<String> paid) {
        Map<Long, BigDecimal> payments = new LinkedHashMap<>();
        if (supplierIds != null) {
            for (int i = 0; i < supplierIds.size(); i++) {
                payments.put(supplierIds.get(i), Amounts.parse(Amounts.at(paid, i)));
            }
        }
        dayCloseService.recordSupplierPayments(date, payments);
        dayCloseService.finish(date);
        return "redirect:/close?date=" + date + "&step=done";
    }

    private List<StartedRow> startedRows(LocalDate day) {
        return dayCloseService.startedJobs(day).stream()
                .map(s -> new StartedRow(s, jobLabel(s.job())))
                .toList();
    }

    /** The day the banner is asking about if it's showing, otherwise today. */
    private LocalDate defaultDay() {
        LocalDate asked = dayCloseService.dayBeingAsked();
        return asked != null ? asked : dayCloseService.today();
    }

    private String next(LocalDate date, int step) {
        return "redirect:/close?date=" + date + "&step=" + step;
    }

    private static int parseStep(String step) {
        try {
            return Integer.parseInt(step);
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    private String jobLabel(Job job) {
        return label(job.getCustomerId(), jobService.vehicleLabelFor(job));
    }

    private String label(Long customerId, String vehicleLabel) {
        String customer = customerId == null ? null
                : customerService.findById(customerId)
                        .map(c -> StringUtils.hasText(c.getName()) ? c.getName() : c.getPhone()).orElse(null);
        String joined = String.join(" — ", Stream.of(customer, vehicleLabel).filter(StringUtils::hasText).toList());
        return StringUtils.hasText(joined) ? joined : "Walk-in";
    }

    public record QuoteRow(Quote quote, BigDecimal total, String label) {
    }

    public record JobRow(Job job, String label) {
    }

    public record StartedRow(DayCloseService.StartedJob started, String label) {
    }
}
