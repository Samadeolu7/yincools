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
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
                                HttpServletRequest request, RedirectAttributes redirect) {
        List<String> bad = new ArrayList<>();
        List<Decision> decisions = new ArrayList<>();
        for (String key : request.getParameterMap().keySet()) {
            if (key.startsWith("outcome_")) {
                Long quoteId = Long.valueOf(key.substring("outcome_".length()));
                Outcome outcome = Outcome.valueOf(request.getParameter(key));
                String price = outcome == Outcome.YES ? request.getParameter("price_" + quoteId) : null;
                read(price, bad).ifPresent(amount ->
                        decisions.add(new Decision(quoteId, outcome, amount.orElse(null))));
            }
        }
        dayCloseService.recordDecisions(date, decisions);
        return after(date, 1, 2, bad, redirect);
    }

    @PostMapping("/2")
    public String saveStarted(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                              HttpServletRequest request) {
        List<Long> started = Amounts.values(request, "started").stream().map(Long::valueOf).toList();
        if (!started.isEmpty()) {
            dayCloseService.markStarted(date, started);
        }
        return next(date, 3);
    }

    @PostMapping("/3")
    public String savePartCosts(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                                HttpServletRequest request, RedirectAttributes redirect) {
        List<String> itemIds = Amounts.values(request, "itemId");
        List<String> costs = Amounts.values(request, "cost");
        List<String> suppliers = Amounts.values(request, "supplier");
        List<String> bad = new ArrayList<>();
        List<PartCost> answers = new ArrayList<>();
        for (int i = 0; i < itemIds.size(); i++) {
            Long itemId = Long.valueOf(itemIds.get(i));
            String supplier = Amounts.at(suppliers, i);
            read(Amounts.at(costs, i), bad).ifPresent(cost ->
                    answers.add(new PartCost(itemId, cost.orElse(null), supplier)));
        }
        dayCloseService.savePartCosts(date, answers);
        return after(date, 3, 4, bad, redirect);
    }

    @PostMapping("/4")
    public String saveExtras(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                             @RequestParam(defaultValue = "next") String then,
                             HttpServletRequest request, RedirectAttributes redirect) {
        List<String> ids = Amounts.values(request, "extraId");
        List<String> jobs = Amounts.values(request, "extraJob");
        List<String> parts = Amounts.values(request, "extraPart");
        List<String> costs = Amounts.values(request, "extraCost");
        List<String> suppliers = Amounts.values(request, "extraSupplier");
        Set<Long> remove = new HashSet<>();
        Amounts.values(request, "removeId").forEach(id -> remove.add(Long.valueOf(id)));

        List<String> bad = new ArrayList<>();
        List<ExtraPart> extras = new ArrayList<>();
        for (int i = 0; i < ids.size(); i++) {
            Long id = StringUtils.hasText(ids.get(i)) ? Long.valueOf(ids.get(i)) : null;
            String job = Amounts.at(jobs, i);
            Long jobId = StringUtils.hasText(job) ? Long.valueOf(job) : null;
            String part = Amounts.at(parts, i);
            String supplier = Amounts.at(suppliers, i);
            boolean removing = id != null && remove.contains(id);
            if (removing) {
                extras.add(new ExtraPart(id, jobId, part, null, supplier, true));
                continue;
            }
            read(Amounts.at(costs, i), bad).ifPresent(cost ->
                    extras.add(new ExtraPart(id, jobId, part, cost.orElse(null), supplier, false)));
        }
        dayCloseService.saveExtras(date, extras);
        if (!bad.isEmpty()) {
            return after(date, 4, 5, bad, redirect);
        }
        return "more".equals(then) ? "redirect:/close?date=" + date + "&step=4" : next(date, 5);
    }

    @PostMapping("/5")
    public String savePayments(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                               HttpServletRequest request, RedirectAttributes redirect) {
        List<String> supplierIds = Amounts.values(request, "paySupplierId");
        List<String> paid = Amounts.values(request, "paid");
        List<String> bad = new ArrayList<>();
        Map<Long, BigDecimal> payments = new LinkedHashMap<>();
        for (int i = 0; i < supplierIds.size(); i++) {
            Long supplierId = Long.valueOf(supplierIds.get(i));
            read(Amounts.at(paid, i), bad).ifPresent(amount -> payments.put(supplierId, amount.orElse(null)));
        }
        dayCloseService.recordSupplierPayments(date, payments);
        if (!bad.isEmpty()) {
            return after(date, 5, 5, bad, redirect);
        }
        dayCloseService.finish(date);
        return "redirect:/close?date=" + date + "&step=done";
    }

    /**
     * Reads one amount box. Empty Optional = unreadable (noted in bad, and
     * the line is left exactly as it was); Optional of an empty Optional =
     * left blank; otherwise the amount.
     */
    private static Optional<Optional<BigDecimal>> read(String raw, List<String> bad) {
        try {
            return Optional.of(Optional.ofNullable(Amounts.parse(raw)));
        } catch (Amounts.BadAmount e) {
            bad.add(raw.trim());
            return Optional.empty();
        }
    }

    /** Moves on, unless something couldn't be read -- then stays on this step and says what. */
    private String after(LocalDate date, int step, int nextStep, List<String> bad, RedirectAttributes redirect) {
        if (bad.isEmpty()) {
            return next(date, nextStep);
        }
        redirect.addFlashAttribute("badAmounts", bad);
        return next(date, step);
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
