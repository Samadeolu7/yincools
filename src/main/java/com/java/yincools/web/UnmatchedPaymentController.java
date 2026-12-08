package com.java.yincools.web;

import com.java.yincools.domain.PaymentMatchService;
import com.java.yincools.domain.model.Job;
import com.java.yincools.domain.model.Quote;
import com.java.yincools.domain.model.UnmatchedPayment;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * "Money to match": payments put aside from Telegram because Dad didn't know
 * who they were from. Each one gets a pick list -- everyone who owes (most
 * likely first) and quotes still waiting for an answer -- or "not a customer
 * payment". Open to both accounts.
 */
@Controller
@RequiredArgsConstructor
public class UnmatchedPaymentController {

    private final PaymentMatchService matcher;

    @GetMapping("/payments/unmatched")
    public String list(Model model) {
        LocalDate today = LocalDate.now();
        List<Option> quotes = matcher.quotesWaiting(today).stream()
                .map(q -> new Option("q" + q.getId(), matcher.label(q) + " · quoted NGN " + money(matcher.quotedTotal(q))))
                .toList();
        List<Row> rows = matcher.openUnmatched().stream()
                .map(p -> new Row(p, matcher.candidates(p.getAmount(), PaymentMatchService.nameHint(p.getNote()))
                        .stream().map(this::option).toList(), quotes))
                .toList();
        model.addAttribute("rows", rows);
        model.addAttribute("total", matcher.openUnmatchedTotal());
        return "unmatched-payments";
    }

    @PostMapping("/payments/unmatched/{id:\\d+}/match")
    public String match(@PathVariable Long id, @RequestParam String target, RedirectAttributes redirect) {
        UnmatchedPayment payment = matcher.findUnmatched(id).orElse(null);
        boolean done = false;
        if (payment != null && target.length() > 1) {
            Long targetId = Long.valueOf(target.substring(1));
            done = target.startsWith("j") ? matcher.match(id, targetId, LocalDate.now())
                    : target.startsWith("q") && matcher.matchToQuote(id, targetId, LocalDate.now());
        }
        redirect.addFlashAttribute("message", done
                ? "NGN " + money(payment.getAmount()) + " recorded as paid on " + payment.getReceivedOn() + "."
                : "That one was already sorted out — nothing changed.");
        return "redirect:/payments/unmatched";
    }

    @PostMapping("/payments/unmatched/{id:\\d+}/dismiss")
    public String dismiss(@PathVariable Long id, RedirectAttributes redirect) {
        boolean done = matcher.dismiss(id, LocalDate.now());
        redirect.addFlashAttribute("message", done ? "Taken off the list — nothing recorded."
                : "That one was already sorted out — nothing changed.");
        return "redirect:/payments/unmatched";
    }

    private Option option(Job job) {
        BigDecimal balance = job.getCachedBalance() == null ? BigDecimal.ZERO : job.getCachedBalance();
        return new Option("j" + job.getId(), matcher.label(job) + " · owes NGN " + money(balance));
    }

    private static String money(BigDecimal amount) {
        return String.format("%,.0f", amount);
    }

    public record Option(String value, String label) {
    }

    public record Row(UnmatchedPayment payment, List<Option> debtors, List<Option> quotes) {
    }
}
