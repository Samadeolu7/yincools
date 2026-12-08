package com.java.yincools.web;

import com.java.yincools.domain.CustomerService;
import com.java.yincools.domain.QuoteService;
import com.java.yincools.domain.SupplierService;
import com.java.yincools.domain.SupplierService.StatementLine;
import com.java.yincools.domain.VehicleService;
import com.java.yincools.domain.model.Quote;
import com.java.yincools.domain.model.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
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

/**
 * "Who I owe" -- every supplier and what we owe them, and one supplier's
 * statement (purchases per quote, payments per day) with a pay form.
 * Open to both accounts: Dad is the one paying them. The older owner-only
 * /suppliers/credit report is a separate controller (SupplierController).
 */
@Controller
@RequiredArgsConstructor
public class SupplierAccountController {

    private final SupplierService supplierService;
    private final QuoteService quoteService;
    private final CustomerService customerService;
    private final VehicleService vehicleService;

    @GetMapping("/suppliers")
    public String list(Model model) {
        model.addAttribute("balances", supplierService.balances());
        model.addAttribute("totalOwed", supplierService.totalOwed());
        return "suppliers";
    }

    @GetMapping("/suppliers/{id:\\d+}")
    public String statement(@PathVariable Long id,
                            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate payDate,
                            Model model) {
        Supplier supplier = supplierService.get(id);
        LocalDate day = payDate != null ? payDate : LocalDate.now();
        List<Row> rows = supplierService.statement(id).stream().map(this::toRow).toList();

        model.addAttribute("supplier", supplier);
        model.addAttribute("owed", supplierService.owedTo(id));
        model.addAttribute("rows", rows);
        model.addAttribute("payDate", day);
        model.addAttribute("paidOnPayDate", supplierService.paidOn(id, day));
        return "supplier";
    }

    @PostMapping("/suppliers/{id:\\d+}/payments")
    public String recordPayment(@PathVariable Long id,
                                @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                                @RequestParam String amount) {
        BigDecimal total = CostCheckController.parseAmount(amount);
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

    private Row toRow(StatementLine line) {
        if (line.payment()) {
            return new Row(line, "Paid", null);
        }
        Quote quote = quoteService.find(line.quoteId()).orElse(null);
        if (quote == null) {
            return new Row(line, "Parts", null);
        }
        String customer = quote.getCustomerId() == null ? null
                : customerService.findById(quote.getCustomerId())
                        .map(c -> StringUtils.hasText(c.getName()) ? c.getName() : c.getPhone()).orElse(null);
        String vehicle = vehicleService.labelFor(quote.getVehicleId(), quote.getVehicleNote());
        String label = String.join(" — ", java.util.stream.Stream.of(customer, vehicle)
                .filter(StringUtils::hasText).toList());
        return new Row(line, StringUtils.hasText(label) ? label : String.format("QT-%06d", quote.getId()),
                "/quotes/" + quote.getId());
    }

    public record Row(StatementLine line, String label, String link) {
    }
}
