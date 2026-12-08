package com.java.yincools.telegram;

import com.java.yincools.domain.DayCloseService;
import com.java.yincools.domain.InsightService;
import com.java.yincools.domain.JobService;
import com.java.yincools.domain.model.Job;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One Telegram chat for money coming in:
 *
 *  - "💰 Payment received" → the bot lists who's likely to have paid (people
 *    who owe, most recent job first) as buttons; tap one → All / Half / Type
 *    amount → recorded, with the new balance and an Undo button.
 *  - Typing an amount ("20k", "Bode paid 20,000") → the bot guesses who sent
 *    it: a name in the message first, then someone owing exactly that, then
 *    anyone owing at least that -- tap to record.
 *  - Mornings: who owes you. 4pm: a nudge to close off the day.
 *
 * Payments go through JobService.recordPayment like the Edit Job screen
 * ("new total paid"), so they're ledger entries like any other. Each button
 * carries the paid total it was offered against, so a double tap or a stale
 * button can't record the same payment twice.
 */
@Component
public class PaymentBot {

    private static final Logger log = LoggerFactory.getLogger(PaymentBot.class);

    static final String PAYMENT_BUTTON = "💰 Payment received";
    static final String OWED_BUTTON = "📋 Who owes me";
    static final int MAX_CHOICES = 8;

    private static final Pattern AMOUNT = Pattern.compile("(?i)(?:₦|ngn|n)?\\s*(\\d[\\d,]*(?:\\.\\d+)?)\\s*(k|m)?\\b");
    private static final Set<String> FILLER = Set.of("paid", "pay", "sent", "send", "has", "have", "just", "naira",
            "ngn", "from", "the", "for", "transfer", "transferred", "received", "me", "to", "of", "and");

    private final TelegramClient client;
    private final TelegramSettings settings;
    private final InsightService insightService;
    private final JobService jobService;
    private final DayCloseService dayCloseService;

    /** "Type the amount" prompts waiting for a reply: prompt message id → job id. Lost on restart, which is harmless. */
    private final Map<Long, Long> amountPrompts = new ConcurrentHashMap<>();

    public PaymentBot(TelegramClient client, TelegramSettings settings, InsightService insightService,
                      JobService jobService, DayCloseService dayCloseService) {
        this.client = client;
        this.settings = settings;
        this.insightService = insightService;
        this.jobService = jobService;
        this.dayCloseService = dayCloseService;
    }

    // ================================================================ updates

    public void handle(JsonNode update) {
        try {
            if (update.has("callback_query")) {
                handleCallback(update.path("callback_query"));
            } else if (update.has("message")) {
                handleMessage(update.path("message"));
            }
        } catch (RuntimeException e) {
            log.warn("Telegram update {} failed", update.path("update_id").asLong(), e);
        }
    }

    private void handleMessage(JsonNode message) {
        long chatId = message.path("chat").path("id").asLong();
        String text = message.path("text").asString("").trim();
        String command = text.startsWith("/") ? text.split("[\\s@]", 2)[0].toLowerCase(Locale.ROOT) : null;

        if (settings.chatId() == null) {
            if ("/start".equals(command)) {
                send(chatId, "Hello! To finish setting me up, set APP_TELEGRAM_CHAT_ID=" + chatId
                        + " on the server and restart the app.", null);
            }
            return;
        }
        if (chatId != settings.chatId()) {
            return;
        }

        JsonNode replyTo = message.path("reply_to_message");
        if (!replyTo.isMissingNode() && amountPrompts.containsKey(replyTo.path("message_id").asLong())) {
            Long jobId = amountPrompts.get(replyTo.path("message_id").asLong());
            BigDecimal amount = parseAmount(text);
            if (amount == null) {
                send(chatId, "I couldn't read an amount there. Reply with just the number, e.g. 25000.", null);
                return;
            }
            amountPrompts.remove(replyTo.path("message_id").asLong());
            Job job = jobService.get(jobId);
            recordAndConfirm(chatId, null, job, amount, paid(job));
            return;
        }

        if ("/start".equals(command) || "/menu".equals(command)) {
            send(chatId, "I'll keep track of money coming in. Tap 💰 when someone pays, or just type the amount "
                    + "(e.g. \"20k\" or \"Bode paid 20000\").", menuKeyboard());
        } else if ("/paid".equals(command) || PAYMENT_BUTTON.equals(text)) {
            askWhoPaid(chatId, null, null);
        } else if ("/owed".equals(command) || OWED_BUTTON.equals(text)) {
            sendWhoOwes(chatId);
        } else if (command == null) {
            BigDecimal amount = amountInChat(text);
            if (amount != null) {
                askWhoPaid(chatId, null, amount, nameHint(text));
            }
        }
    }

    private void handleCallback(JsonNode callback) {
        long chatId = callback.path("message").path("chat").path("id").asLong();
        long messageId = callback.path("message").path("message_id").asLong();
        String data = callback.path("data").asString("");
        String callbackId = callback.path("id").asString();
        if (settings.chatId() == null || chatId != settings.chatId()) {
            answer(callbackId, null);
            return;
        }
        String[] parts = data.split(":");
        switch (parts[0]) {
            case "j" -> {
                // picked who paid → how much?
                Job job = jobService.get(Long.valueOf(parts[1]));
                answer(callbackId, null);
                askHowMuch(chatId, messageId, job);
            }
            case "pa" -> {
                // pa:<jobId>:<amount>:<paidBefore>
                Job job = jobService.get(Long.valueOf(parts[1]));
                BigDecimal amount = new BigDecimal(parts[2]);
                BigDecimal paidBefore = new BigDecimal(parts[3]);
                if (paid(job).compareTo(paidBefore) != 0) {
                    answer(callbackId, "Already recorded — nothing changed.");
                    return;
                }
                answer(callbackId, null);
                recordAndConfirm(chatId, messageId, job, amount, paidBefore);
            }
            case "ty" -> {
                Job job = jobService.get(Long.valueOf(parts[1]));
                answer(callbackId, null);
                Map<String, Object> forceReply = Map.of("force_reply", true, "input_field_placeholder", "e.g. 25000");
                Long promptId = send(chatId, "How much did " + label(job) + " pay? Reply to this message with the amount.",
                        forceReply);
                if (promptId != null) {
                    amountPrompts.put(promptId, job.getId());
                }
            }
            case "un" -> {
                // un:<jobId>:<paidBefore>:<paidAfter>
                Job job = jobService.get(Long.valueOf(parts[1]));
                BigDecimal paidBefore = new BigDecimal(parts[2]);
                BigDecimal paidAfter = new BigDecimal(parts[3]);
                if (paid(job).compareTo(paidAfter) != 0) {
                    answer(callbackId, "Can't undo — this job's payments changed since. Fix it in the app.");
                    return;
                }
                jobService.recordPayment(job.getId(), paidBefore);
                answer(callbackId, "Undone");
                edit(chatId, messageId, "↩️ Undone — " + label(job) + " owes " + naira(balance(jobService.get(job.getId()))) + ".", null);
            }
            case "who" -> {
                answer(callbackId, null);
                askWhoPaid(chatId, messageId, null);
            }
            case "other" -> {
                answer(callbackId, null);
                String link = settings.link("/history");
                edit(chatId, messageId, "Not on the list? For now, record it in the app"
                        + (link == null ? " (History → find the job → Edit)." : ":"),
                        link == null ? null : urlButton("Open History", link));
            }
            case "x" -> {
                answer(callbackId, null);
                edit(chatId, messageId, "OK — nothing recorded.", null);
            }
            default -> answer(callbackId, null);
        }
    }

    // ================================================================ conversation

    private void askWhoPaid(long chatId, Long editMessageId, BigDecimal amount) {
        askWhoPaid(chatId, editMessageId, amount, null);
    }

    private void askWhoPaid(long chatId, Long editMessageId, BigDecimal amount, String nameHint) {
        List<Job> candidates = candidates(amount, nameHint);
        if (candidates.isEmpty()) {
            String text = "Nobody owes you anything right now. 🎉";
            if (editMessageId != null) {
                edit(chatId, editMessageId, text, null);
            } else {
                send(chatId, text, null);
            }
            return;
        }
        List<List<Map<String, Object>>> rows = new ArrayList<>();
        for (Job job : candidates.subList(0, Math.min(MAX_CHOICES, candidates.size()))) {
            String data = amount == null
                    ? "j:" + job.getId()
                    : "pa:" + job.getId() + ":" + plain(amount) + ":" + plain(paid(job));
            rows.add(List.of(button(label(job) + " · owes " + naira(balance(job)), data)));
        }
        rows.add(List.of(button("Someone else…", "other"), button("Cancel", "x")));
        Map<String, Object> markup = Map.of("inline_keyboard", rows);
        String text = amount == null ? "Who paid?" : "Who sent " + naira(amount) + "?";
        if (editMessageId != null) {
            edit(chatId, editMessageId, text, markup);
        } else {
            send(chatId, text, markup);
        }
    }

    private void askHowMuch(long chatId, long messageId, Job job) {
        BigDecimal balance = balance(job);
        String paidBefore = plain(paid(job));
        List<List<Map<String, Object>>> rows = new ArrayList<>();
        List<Map<String, Object>> quick = new ArrayList<>();
        quick.add(button("All " + naira(balance), "pa:" + job.getId() + ":" + plain(balance) + ":" + paidBefore));
        BigDecimal half = balance.divide(BigDecimal.valueOf(2), 0, RoundingMode.HALF_UP);
        if (half.signum() > 0 && half.compareTo(balance) < 0) {
            quick.add(button("Half " + naira(half), "pa:" + job.getId() + ":" + plain(half) + ":" + paidBefore));
        }
        rows.add(quick);
        rows.add(List.of(button("✏️ Type amount", "ty:" + job.getId())));
        rows.add(List.of(button("« Back", "who")));
        edit(chatId, messageId, label(job) + " owes " + naira(balance) + ". How much did they pay?",
                Map.of("inline_keyboard", rows));
    }

    private void recordAndConfirm(long chatId, Long messageId, Job job, BigDecimal amount, BigDecimal paidBefore) {
        if (amount.signum() <= 0) {
            send(chatId, "That amount needs to be more than zero.", null);
            return;
        }
        BigDecimal paidAfter = paidBefore.add(amount);
        jobService.recordPayment(job.getId(), paidAfter);
        Job updated = jobService.get(job.getId());
        BigDecimal left = balance(updated);
        String text = "✅ " + naira(amount) + " from " + label(updated) + " recorded. "
                + (left.signum() > 0 ? "Still owes " + naira(left) + "."
                : left.signum() == 0 ? "Paid in full. 🎉" : "That's " + naira(left.negate()) + " more than they owed.");
        Map<String, Object> undo = Map.of("inline_keyboard", List.of(List.of(
                button("↩️ Undo", "un:" + job.getId() + ":" + plain(paidBefore) + ":" + plain(paidAfter)))));
        if (messageId != null) {
            edit(chatId, messageId, text, undo);
        } else {
            send(chatId, text, undo);
        }
    }

    private void sendWhoOwes(long chatId) {
        List<Job> debtors = candidates(null, null);
        if (debtors.isEmpty()) {
            send(chatId, "Nobody owes you anything right now. 🎉", null);
            return;
        }
        send(chatId, whoOwesText(debtors), Map.of("inline_keyboard",
                List.of(List.of(button(PAYMENT_BUTTON, "who")))));
    }

    // ================================================================ scheduled

    /** Morning list of who owes. Skipped when nobody does -- no news isn't worth a ping. */
    public void sendMorningDigest() {
        if (!settings.enabled() || settings.chatId() == null) {
            return;
        }
        List<Job> debtors = candidates(null, null);
        if (debtors.isEmpty()) {
            return;
        }
        send(settings.chatId(), "Good morning. " + whoOwesText(debtors), Map.of("inline_keyboard",
                List.of(List.of(button(PAYMENT_BUTTON, "who")))));
    }

    /** 4pm nudge to close off the day -- only when the app's own banner would show. */
    public void sendCloseReminder() {
        if (!settings.enabled() || settings.chatId() == null || dayCloseService.bannerText() == null) {
            return;
        }
        String link = settings.link("/close");
        send(settings.chatId(), "Time to close off today: who went ahead, which jobs started, and what the parts cost.",
                link == null ? null : urlButton("Close off today", link));
    }

    // ================================================================ who's likely to have paid

    /**
     * Everyone who owes, ranked by how likely they are to be this payment:
     * a name typed in the message, then owing exactly this amount, then
     * owing at least this amount, then everyone else -- most recent job
     * first within each group.
     */
    List<Job> candidates(BigDecimal amount, String nameHint) {
        List<String> hintWords = nameHint == null ? List.of()
                : List.of(nameHint.toLowerCase(Locale.ROOT).split("\\s+")).stream()
                        .filter(w -> w.length() >= 2 && !FILLER.contains(w)).toList();
        Map<Job, Integer> rank = new LinkedHashMap<>();
        for (Job job : insightService.debtorList()) {
            int r = 3;
            String label = label(job).toLowerCase(Locale.ROOT);
            if (!hintWords.isEmpty() && hintWords.stream().anyMatch(label::contains)) {
                r = 0;
            } else if (amount != null && balance(job).compareTo(amount) == 0) {
                r = 1;
            } else if (amount != null && balance(job).compareTo(amount) > 0) {
                r = 2;
            }
            rank.put(job, r);
        }
        return rank.keySet().stream()
                .sorted(Comparator.<Job>comparingInt(rank::get)
                        .thenComparing(Job::getDate, Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(Job::getId, Comparator.reverseOrder()))
                .toList();
    }

    static BigDecimal parseAmount(String text) {
        if (!StringUtils.hasText(text)) {
            return null;
        }
        Matcher m = AMOUNT.matcher(text);
        if (!m.find()) {
            return null;
        }
        BigDecimal value = new BigDecimal(m.group(1).replace(",", ""));
        if (m.group(2) != null) {
            value = value.multiply(BigDecimal.valueOf(m.group(2).equalsIgnoreCase("k") ? 1_000 : 1_000_000));
        }
        return value.signum() > 0 ? value.stripTrailingZeros() : null;
    }

    private static final Pattern NUMBER = Pattern.compile(
            "(?i)(?<![\\p{L}\\d])(₦|ngn|n)?\\s*(\\d[\\d,]*(?:\\.\\d+)?)\\s*(k|m)?(?![\\p{L}\\d])");
    private static final Pattern PAYMENT_WORDS = Pattern.compile(
            "(?i)\\b(paid|pay|payment|sent|send|transfer|transferred|deposit|deposited|received|cash|balance|bal)\\b");

    /**
     * An amount in a message typed without being asked -- stricter than
     * parseAmount, because plenty of chat has numbers in it that aren't
     * money ("Camry 2015", "see you at 3"). Takes the one number marked as
     * money (₦/N prefix, k/m suffix); failing that, the only number in a
     * message that is just a number or talks about paying. Anything less
     * clear is ignored -- he can always tap 💰 instead.
     */
    static BigDecimal amountInChat(String text) {
        if (!StringUtils.hasText(text)) {
            return null;
        }
        List<BigDecimal> marked = new ArrayList<>();
        List<BigDecimal> plain = new ArrayList<>();
        Matcher m = NUMBER.matcher(text);
        while (m.find()) {
            BigDecimal value = new BigDecimal(m.group(2).replace(",", ""));
            if (m.group(3) != null) {
                value = value.multiply(BigDecimal.valueOf(m.group(3).equalsIgnoreCase("k") ? 1_000 : 1_000_000));
            }
            (m.group(1) != null || m.group(3) != null ? marked : plain).add(value);
        }
        BigDecimal amount;
        if (marked.size() == 1) {
            amount = marked.get(0);
        } else if (marked.isEmpty() && plain.size() == 1
                && (text.trim().matches("[\\d,.]+") || PAYMENT_WORDS.matcher(text).find())) {
            amount = plain.get(0);
        } else {
            return null;
        }
        return amount.compareTo(BigDecimal.valueOf(100)) >= 0 ? amount.stripTrailingZeros() : null;
    }

    static String nameHint(String text) {
        String withoutAmount = AMOUNT.matcher(text).replaceAll(" ");
        String hint = withoutAmount.replaceAll("[^\\p{L}\\s]", " ").trim();
        return hint.isEmpty() ? null : hint;
    }

    // ================================================================ helpers

    private String whoOwesText(List<Job> debtors) {
        StringBuilder sb = new StringBuilder("Who owes you:\n");
        BigDecimal total = BigDecimal.ZERO;
        for (Job job : debtors) {
            sb.append("• ").append(label(job)).append(" — ").append(naira(balance(job))).append('\n');
            total = total.add(balance(job));
        }
        sb.append("Total: ").append(naira(total));
        return sb.toString();
    }

    String label(Job job) {
        String customer = jobService.customerFor(job)
                .map(c -> StringUtils.hasText(c.getName()) ? c.getName() : c.getPhone()).orElse(null);
        String vehicle = jobService.vehicleLabelFor(job);
        String joined = String.join(" — ", java.util.stream.Stream.of(customer, vehicle).filter(StringUtils::hasText).toList());
        return StringUtils.hasText(joined) ? joined : "Walk-in #" + job.getId();
    }

    private static BigDecimal balance(Job job) {
        return job.getCachedBalance() == null ? BigDecimal.ZERO : job.getCachedBalance();
    }

    private static BigDecimal paid(Job job) {
        return job.getCachedPaid() == null ? BigDecimal.ZERO : job.getCachedPaid();
    }

    static String naira(BigDecimal amount) {
        return "₦" + String.format("%,.0f", amount);
    }

    private static String plain(BigDecimal amount) {
        return amount.stripTrailingZeros().toPlainString();
    }

    private static Map<String, Object> button(String text, String data) {
        return Map.of("text", text, "callback_data", data);
    }

    private static Map<String, Object> urlButton(String text, String url) {
        return Map.of("inline_keyboard", List.of(List.of(Map.of("text", text, "url", url))));
    }

    private static Map<String, Object> menuKeyboard() {
        return Map.of("keyboard", List.of(List.of(Map.of("text", PAYMENT_BUTTON)), List.of(Map.of("text", OWED_BUTTON))),
                "resize_keyboard", true, "is_persistent", true);
    }

    private Long send(long chatId, String text, Map<String, Object> markup) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("chat_id", chatId);
        payload.put("text", text);
        if (markup != null) {
            payload.put("reply_markup", markup);
        }
        JsonNode result = client.call("sendMessage", payload);
        return result.has("message_id") ? result.path("message_id").asLong() : null;
    }

    private void edit(long chatId, long messageId, String text, Map<String, Object> markup) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("chat_id", chatId);
        payload.put("message_id", messageId);
        payload.put("text", text);
        payload.put("reply_markup", markup != null ? markup : Map.of("inline_keyboard", List.of()));
        client.call("editMessageText", payload);
    }

    private void answer(String callbackId, String text) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("callback_query_id", callbackId);
        if (text != null) {
            payload.put("text", text);
            payload.put("show_alert", true);
        }
        client.call("answerCallbackQuery", payload);
    }
}
