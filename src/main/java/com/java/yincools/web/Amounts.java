package com.java.yincools.web;

import org.springframework.util.StringUtils;

import java.math.BigDecimal;

/** Parses what Dad types into an amount box: "12000", "12,000", "NGN 12,000". Blank → null ("not answered"), never zero. */
final class Amounts {

    private Amounts() {
    }

    static BigDecimal parse(String raw) {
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

    static String at(java.util.List<String> values, int i) {
        return values != null && i < values.size() ? values.get(i) : null;
    }
}
