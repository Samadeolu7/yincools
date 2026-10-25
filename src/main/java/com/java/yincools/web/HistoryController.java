package com.java.yincools.web;

import com.java.yincools.domain.HistoryService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.List;

/** Jobs and quotes together -- not under /jobs since it isn't only jobs. */
@Controller
@RequiredArgsConstructor
public class HistoryController {

    private final HistoryService historyService;

    @GetMapping("/history")
    public String history(@RequestParam(required = false) String q,
                           @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                           @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                           Model model) {
        model.addAttribute("q", q);
        model.addAttribute("from", from);
        model.addAttribute("to", to);
        model.addAttribute("filtered", StringUtils.hasText(q) || from != null || to != null);
        model.addAttribute("ranges", quickRanges(LocalDate.now()));
        model.addAttribute("entries", historyService.search(q, from, to));
        model.addAttribute("maxResults", HistoryService.MAX_RESULTS);
        return "history";
    }

    /** One-tap date ranges -- the week starts Monday, same as the Week screen (InsightService.weeklySummary). */
    private List<QuickRange> quickRanges(LocalDate today) {
        return List.of(
                new QuickRange("Today", today, today),
                new QuickRange("This week", today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)), today),
                new QuickRange("This month", today.withDayOfMonth(1), today),
                new QuickRange("Last month", today.minusMonths(1).withDayOfMonth(1), today.withDayOfMonth(1).minusDays(1)));
    }

    public record QuickRange(String label, LocalDate from, LocalDate to) {
    }
}
