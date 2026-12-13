package com.java.yincools.web;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads what Dad types into an amount box: "12000", "12,000", "N12,000",
 * "₦ 12 000", "12k", "1.5m". Blank means "not answered" (null), never zero.
 * Anything else -- a negative, a typo like "12,0o0", two numbers -- is
 * refused with BadAmount rather than guessed at, so a slip of the thumb
 * never silently saves the wrong figure or wipes an earlier answer.
 */
final class Amounts {

    private static final Pattern AMOUNT = Pattern.compile("(\\d+(?:\\.\\d+)?)([km]?)");

    private Amounts() {
    }

    static final class BadAmount extends IllegalArgumentException {
        BadAmount(String raw) {
            super("Couldn't read \"" + raw.trim() + "\" as an amount");
        }
    }

    static BigDecimal parse(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        String s = raw.trim().toLowerCase(Locale.ROOT)
                .replace("₦", "")
                .replaceFirst("^(ngn|naira|n)", "")
                .trim()
                .replaceAll("[,_]", "")
                // a space only as a thousands separator ("12 000"); "12000 15000" stays two numbers
                .replaceAll("(?<=\\d) (?=\\d{3}\\b)", "")
                .replaceAll("\\s+(?=[km]$)", "");
        Matcher m = AMOUNT.matcher(s);
        if (!m.matches()) {
            throw new BadAmount(raw);
        }
        BigDecimal value = new BigDecimal(m.group(1));
        BigDecimal amount = switch (m.group(2)) {
            case "k" -> value.multiply(BigDecimal.valueOf(1_000));
            case "m" -> value.multiply(BigDecimal.valueOf(1_000_000));
            default -> value;
        };
        BigDecimal trimmed = amount.stripTrailingZeros();
        return trimmed.scale() <= 0 ? trimmed.setScale(0) : trimmed.setScale(2, RoundingMode.HALF_UP);
    }

    static String at(List<String> values, int i) {
        return values != null && i < values.size() ? values.get(i) : null;
    }

    /**
     * Every value of a repeated form field, exactly as sent. Spring's
     * List&lt;String&gt; binding splits a lone value on commas ("12,000" became
     * ["12", "000"]), which is wrong for amounts and supplier names alike.
     */
    static List<String> values(HttpServletRequest request, String name) {
        String[] values = request.getParameterValues(name);
        return values == null ? List.of() : List.of(values);
    }
}
