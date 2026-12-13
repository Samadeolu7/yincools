package com.java.yincools.web;

import com.java.yincools.domain.JobService;
import com.java.yincools.domain.SupplierService;
import com.java.yincools.domain.SupplierService.StatementDay;
import com.java.yincools.domain.model.Job;
import com.java.yincools.domain.model.LedgerEntry;
import com.java.yincools.domain.model.PartPurchase;
import com.java.yincools.domain.model.Supplier;
import com.java.yincools.persistence.LedgerRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.stream.Stream;

/**
 * "Who I owe" -- every supplier and what we owe them, and one supplier's
 * statement (what was bought each day, with the parts, and what was paid)
 * with a pay form. Open to both accounts: Dad is the one paying them.
 */
@Controller
@RequiredArgsConstructor
public class SupplierAccountController {

    private final SupplierService supplierService;
    private final JobService jobService;
    private final LedgerRepository ledgerRepo;

    @GetMapping("/suppliers")
    public String list(Model model, Authentication auth) {
        model.addAttribute("balances", supplierService.balances());
        model.addAttribute("totalOwed", supplierService.totalOwed());
        // Read-only history from the old "bought on credit" tick-box. It was owner-only
        // before, so it stays that way; it isn't folded into any supplier's balance.
        boolean owner = auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_OWNER".equals(a.getAuthority()));
        if (owner) {
            List<LegacyRow> legacy = ledgerRepo.findByPartsSupplierIsNotNullOrderByDateDescIdDesc().stream()
                    .map(this::toLegacyRow).toList();
            model.addAttribute("legacy", legacy);
            model.addAttribute("legacyTotal", legacy.stream().map(r -> r.entry().getSignedAmount())
                    .reduce(BigDecimal.ZERO, BigDecimal::add));
        }
        return "suppliers";
    }

    private LegacyRow toLegacyRow(LedgerEntry entry) {
        String label = null;
        if (entry.getJobId() != null) {
            Job job = jobService.get(entry.getJobId());
            String customer = jobService.customerFor(job)
                    .map(c -> StringUtils.hasText(c.getName()) ? c.getName() : c.getPhone()).orElse(null);
            label = String.join(" — ", Stream.of(customer, jobService.vehicleLabelFor(job))
                    .filter(StringUtils::hasText).toList());
        }
        return new LegacyRow(entry, StringUtils.hasText(label) ? label : "Shared cost");
    }

    public record LegacyRow(LedgerEntry entry, String label) {
    }

    @GetMapping("/suppliers/{id:\\d+}")
    public String statement(@PathVariable Long id,
                            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate payDate,
                            Model model) {
        Supplier supplier = supplierService.get(id);
        LocalDate day = payDate != null ? payDate : LocalDate.now();
        List<DayRow> days = supplierService.statement(id).stream()
                .map(d -> new DayRow(d, d.parts().stream().map(this::toPartRow).toList()))
                .toList();

        model.addAttribute("supplier", supplier);
        model.addAttribute("owed", supplierService.owedTo(id));
        model.addAttribute("days", days);
        model.addAttribute("payDate", day);
        model.addAttribute("paidOnPayDate", supplierService.paidOn(id, day));
        return "supplier";
    }

    @PostMapping("/suppliers/{id:\\d+}/payments")
    public String recordPayment(@PathVariable Long id,
                                @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                                @RequestParam String amount) {
        BigDecimal total;
        try {
            total = Amounts.parse(amount);
        } catch (Amounts.BadAmount e) {
            return "redirect:/suppliers/" + id + "?bad";
        }
        if (total != null) {
            supplierService.recordPaymentTotal(id, date, total);
        }
        return "redirect:/suppliers/" + id + "?saved";
    }

    @PostMapping("/suppliers/{id:\\d+}/details")
    public String updateDetails(@PathVariable Long id,
                                @RequestParam(required = false) String name,
                                @RequestParam(required = false) String phone) {
        supplierService.updateDetails(id, name, phone);
        return "redirect:/suppliers/" + id;
    }

    private PartRow toPartRow(PartPurchase purchase) {
        String forWhom = null;
        if (purchase.getJobId() != null) {
            Job job = jobService.get(purchase.getJobId());
            String customer = jobService.customerFor(job)
                    .map(c -> StringUtils.hasText(c.getName()) ? c.getName() : c.getPhone()).orElse(null);
            forWhom = String.join(", ", Stream.of(customer, jobService.vehicleLabelFor(job))
                    .filter(StringUtils::hasText).toList());
        }
        return new PartRow(purchase, StringUtils.hasText(forWhom) ? forWhom : null);
    }

    public record DayRow(StatementDay day, List<PartRow> parts) {
    }

    public record PartRow(PartPurchase purchase, String forWhom) {
    }
}
