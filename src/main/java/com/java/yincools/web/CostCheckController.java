package com.java.yincools.web;

import com.java.yincools.domain.CostCheckService;
import com.java.yincools.domain.CostCheckService.CostAnswer;
import com.java.yincools.domain.CostCheckService.QuoteLines;
import com.java.yincools.domain.CustomerService;
import com.java.yincools.domain.SupplierService;
import com.java.yincools.domain.VehicleService;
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
import java.util.List;

/**
 * Today's Costs -- the end-of-day "what did everything you quoted actually
 * cost, and who did you buy it from?" screen. Reached from the banner that
 * shows on every main screen in the evening (see CostCheckService.bannerText)
 * and from This Week.
 */
@Controller
@RequestMapping("/costs")
@RequiredArgsConstructor
public class CostCheckController {

    private final CostCheckService costCheckService;
    private final CustomerService customerService;
    private final VehicleService vehicleService;
    private final SupplierService supplierService;

    @GetMapping
    public String form(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                       Model model) {
        LocalDate day = date != null ? date : costCheckService.today();

        List<QuoteGroup> groups = costCheckService.linesFor(day).stream()
                .map(this::toGroup)
                .toList();

        model.addAttribute("day", day);
        model.addAttribute("isToday", day.equals(costCheckService.today()));
        model.addAttribute("today", costCheckService.today());
        model.addAttribute("groups", groups);
        model.addAttribute("summary", costCheckService.summaryFor(day));
        model.addAttribute("suppliers", supplierService.nameSuggestions());
        model.addAttribute("daysWaiting", costCheckService.daysWaiting().stream()
                .filter(d -> !d.equals(day)).toList());
        return "costs";
    }

    @PostMapping
    public String save(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                       @RequestParam(name = "itemId", required = false) List<Long> itemIds,
                       @RequestParam(name = "cost", required = false) List<String> costs,
                       @RequestParam(name = "supplier", required = false) List<String> suppliers,
                       @RequestParam(name = "paySupplierId", required = false) List<Long> paySupplierIds,
                       @RequestParam(name = "paid", required = false) List<String> paidAmounts) {
        List<CostAnswer> answers = new ArrayList<>();
        if (itemIds != null) {
            for (int i = 0; i < itemIds.size(); i++) {
                answers.add(new CostAnswer(itemIds.get(i),
                        parseAmount(at(costs, i)),
                        at(suppliers, i)));
            }
        }
        costCheckService.recordAnswers(date, answers);

        // "Paid them that day" per supplier -- blank leaves it as it was (unpaid = on credit).
        if (paySupplierIds != null) {
            for (int i = 0; i < paySupplierIds.size(); i++) {
                BigDecimal paid = parseAmount(at(paidAmounts, i));
                if (paid != null) {
                    supplierService.recordPaymentTotal(paySupplierIds.get(i), date, paid);
                }
            }
        }
        return "redirect:/costs?date=" + date + "&saved";
    }

    private QuoteGroup toGroup(QuoteLines lines) {
        Quote quote = lines.quote();
        String customerLabel = quote.getCustomerId() == null ? null
                : customerService.findById(quote.getCustomerId())
                        .map(c -> StringUtils.hasText(c.getName()) ? c.getName() : c.getPhone())
                        .orElse(null);
        return new QuoteGroup(lines, customerLabel, vehicleService.labelFor(quote.getVehicleId(), quote.getVehicleNote()));
    }

    private static String at(List<String> values, int i) {
        return values != null && i < values.size() ? values.get(i) : null;
    }

    /** Accepts "12000", "12,000", "NGN 12,000" -- blank means "not answered yet", not zero. */
    static BigDecimal parseAmount(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        String cleaned = raw.replaceAll("[^0-9.]", "");
        if (cleaned.isEmpty()) {
            return null;
        }
        try {
            return new BigDecimal(cleaned);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public record QuoteGroup(QuoteLines lines, String customerLabel, String vehicleLabel) {
    }
}
