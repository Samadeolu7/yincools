package com.java.yincools.telegram;

import com.java.yincools.domain.DayCloseService;
import com.java.yincools.domain.JobService;
import com.java.yincools.domain.PaymentMatchService;
import com.java.yincools.domain.model.Job;
import com.java.yincools.domain.model.Quote;
import com.java.yincools.domain.model.UnmatchedPayment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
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
 *  - "Someone else…" when they're not on the list: search by name, plate or
 *    phone; a deposit on a quote nobody has answered yet; put it aside to
 *    sort out later (see UnmatchedPayment); or not a customer payment.
 *  - Mornings: who owes you, and any money still put aside. 4pm: a nudge to
 *    close off the day.
 *
 * Payments go through JobService.recordPayment like the Edit Job screen
 * ("new total paid"), so they're ledger entries like any other. Each button
 * carries the paid total it was offered against, so a double tap or a stale
 * button can't record the same payment twice.
 *
 * Callback data (Telegram caps it at 64 bytes; [amt] = optional amount):
 *   w[:amt] who paid · j:job pick · pa:job:amt:paidBefore record · ty:job type ·
 *   un:job:before:after undo · o[:amt] someone else · s[:amt] search ·
 *   qs[:amt] quotes waiting · q:quote pick · qa:quote:amt deposit · qt:quote type ·
 *   pk[:amt] put aside · nc not a customer payment · x cancel ·
 *   um next put-aside · mu:u:job match it · uq:u quotes for it · mq:u:quote match to quote ·
 *   nu:u not a customer payment · ux later
 */
@Component
public class PaymentBot {

    private static final Logger log = LoggerFactory.getLogger(PaymentBot.class);

    static final String PAYMENT_BUTTON = "💰 Payment received";
    static final String OWED_BUTTON = "📋 Who owes me";
    static final int MAX_CHOICES = 8;
    private static final int REMEMBERED = 200;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH);

    private static final Pattern AMOUNT = Pattern.compile("(?i)(?:₦|ngn|n)?\\s*(\\d[\\d,]*(?:\\.\\d+)?)\\s*(k|m)?\\b");

    private final TelegramClient client;
    private final TelegramSettings settings;
    private final JobService jobService;
    private final DayCloseService dayCloseService;
    private final PaymentMatchService matcher;

    /** What a ForceReply prompt is waiting for. */
    enum Kind { JOB_AMOUNT, QUOTE_AMOUNT, SEARCH, PARK_AMOUNT }

    record Prompt(Kind kind, Long id, BigDecimal amount, String note) {
    }

    /** Prompts waiting for a reply, by prompt message id. Lost on restart -- he just taps again. */
    private final Map<Long, Prompt> prompts = remembering();

    /** What he typed that started a "who paid?" question, by the question's message id -- kept with money put aside. */
    private final Map<Long, String> notes = remembering();

    public PaymentBot(TelegramClient client, TelegramSettings settings, JobService jobService,
                      DayCloseService dayCloseService, PaymentMatchService matcher) {
        this.client = client;
        this.settings = settings;
        this.jobService = jobService;
        this.dayCloseService = dayCloseService;
        this.matcher = matcher;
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
        long messageId = message.path("message_id").asLong();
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
        Prompt prompt = replyTo.isMissingNode() ? null : prompts.get(replyTo.path("message_id").asLong());
        if (prompt != null) {
            answerPrompt(chatId, messageId, replyTo.path("message_id").asLong(), prompt, text);
            return;
        }

        if ("/start".equals(command) || "/menu".equals(command)) {
            send(chatId, "I'll keep track of money coming in. Tap 💰 when someone pays, or just type the amount "
                    + "(e.g. \"20k\" or \"Bode paid 20000\").", menuKeyboard());
        } else if ("/paid".equals(command) || PAYMENT_BUTTON.equals(text)) {
            askWhoPaid(chatId, null, null, null);
        } else if ("/owed".equals(command) || OWED_BUTTON.equals(text)) {
            sendWhoOwes(chatId);
        } else if (command == null) {
            BigDecimal amount = amountInChat(text);
            if (amount != null) {
                Long questionId = askWhoPaid(chatId, null, amount, nameHint(text));
                if (questionId != null) {
                    notes.put(questionId, text);
                }
            }
        }
    }

    private void answerPrompt(long chatId, long messageId, long promptId, Prompt prompt, String text) {
        if (prompt.kind() == Kind.SEARCH) {
            prompts.remove(promptId);
            sendSearchResults(chatId, text, prompt.amount(), prompt.note());
            return;
        }
        BigDecimal amount = parseAmount(text);
        if (amount == null) {
            send(chatId, "I couldn't read an amount there. Reply with just the number, e.g. 25000.", null);
            return;
        }
        prompts.remove(promptId);
        switch (prompt.kind()) {
            case JOB_AMOUNT -> {
                Job job = jobService.get(prompt.id());
                recordAndConfirm(chatId, null, job, amount, paid(job), null);
            }
            case QUOTE_AMOUNT -> recordQuoteDeposit(chatId, null, false, prompt.id(), amount);
            case PARK_AMOUNT -> park(chatId, null, amount, prompt.note(), messageId);
            default -> {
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
            case "w", "who" -> {
                answer(callbackId, null);
                askWhoPaid(chatId, messageId, amountAt(parts, 1), null);
            }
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
                recordAndConfirm(chatId, messageId, job, amount, paidBefore, null);
            }
            case "ty" -> {
                Job job = jobService.get(Long.valueOf(parts[1]));
                answer(callbackId, null);
                prompt(chatId, "How much did " + label(job) + " pay? Reply to this message with the amount.",
                        "e.g. 25000", new Prompt(Kind.JOB_AMOUNT, job.getId(), null, null));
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
                edit(chatId, messageId, "↩️ Undone — " + label(job) + " owes "
                        + naira(balance(jobService.get(job.getId()))) + ".", null);
            }
            case "o", "other" -> {
                answer(callbackId, null);
                showSomeoneElse(chatId, messageId, amountAt(parts, 1));
            }
            case "s" -> {
                answer(callbackId, null);
                prompt(chatId, "Who was it? Reply with a name, plate number or phone number.", "e.g. Bode or ABC123",
                        new Prompt(Kind.SEARCH, null, amountAt(parts, 1), notes.get(messageId)));
            }
            case "qs" -> {
                answer(callbackId, null);
                showQuotesWaiting(chatId, messageId, amountAt(parts, 1));
            }
            case "q" -> {
                answer(callbackId, null);
                askHowMuchForQuote(chatId, messageId, matcher.quote(Long.valueOf(parts[1])));
            }
            case "qa" -> {
                answer(callbackId, null);
                recordQuoteDeposit(chatId, messageId, true, Long.valueOf(parts[1]), new BigDecimal(parts[2]));
            }
            case "qt" -> {
                Quote quote = matcher.quote(Long.valueOf(parts[1]));
                answer(callbackId, null);
                prompt(chatId, "How much did " + matcher.label(quote) + " pay? Reply to this message with the amount.",
                        "e.g. 25000", new Prompt(Kind.QUOTE_AMOUNT, quote.getId(), null, null));
            }
            case "pk" -> {
                answer(callbackId, null);
                BigDecimal amount = amountAt(parts, 1);
                if (amount == null) {
                    prompt(chatId, "How much came in? Reply with the amount and I'll put it aside.", "e.g. 25000",
                            new Prompt(Kind.PARK_AMOUNT, null, null, notes.get(messageId)));
                } else {
                    park(chatId, messageId, amount, notes.get(messageId), messageId);
                }
            }
            case "nc" -> {
                answer(callbackId, null);
                edit(chatId, messageId, "OK — not a customer payment, so nothing recorded.", null);
            }
            case "um" -> {
                answer(callbackId, null);
                showNextPutAside(chatId, messageId);
            }
            case "mu" -> {
                // mu:<unmatchedId>:<jobId>
                Long unmatchedId = Long.valueOf(parts[1]);
                Optional<UnmatchedPayment> payment = matcher.findUnmatched(unmatchedId);
                if (payment.isEmpty() || !matcher.match(unmatchedId, Long.valueOf(parts[2]), today())) {
                    answer(callbackId, "Already sorted — nothing changed.");
                    return;
                }
                answer(callbackId, null);
                Job job = jobService.get(Long.valueOf(parts[2]));
                afterSortingPutAside(chatId, messageId, "✅ " + naira(payment.get().getAmount()) + " from "
                        + label(job) + " recorded (came in " + payment.get().getReceivedOn().format(DAY) + "). "
                        + owesNow(job));
            }
            case "uq" -> {
                answer(callbackId, null);
                showQuotesForPutAside(chatId, messageId, Long.valueOf(parts[1]));
            }
            case "mq" -> {
                // mq:<unmatchedId>:<quoteId>
                Long unmatchedId = Long.valueOf(parts[1]);
                Optional<UnmatchedPayment> payment = matcher.findUnmatched(unmatchedId);
                if (payment.isEmpty() || !matcher.matchToQuote(unmatchedId, Long.valueOf(parts[2]), today())) {
                    answer(callbackId, "Already sorted — nothing changed.");
                    return;
                }
                answer(callbackId, null);
                Job job = matcher.jobFor(matcher.quote(Long.valueOf(parts[2]))).orElseThrow();
                afterSortingPutAside(chatId, messageId, "✅ " + naira(payment.get().getAmount()) + " from "
                        + label(job) + " recorded as a deposit. They're now an open job at the quoted "
                        + naira(job.getCachedCharge()) + ". " + owesNow(job));
            }
            case "nu" -> {
                if (!matcher.dismiss(Long.valueOf(parts[1]), today())) {
                    answer(callbackId, "Already sorted — nothing changed.");
                    return;
                }
                answer(callbackId, null);
                afterSortingPutAside(chatId, messageId, "OK — not a customer payment, so it's off the list.");
            }
            case "ux" -> {
                answer(callbackId, null);
                edit(chatId, messageId, "OK — I'll ask again when you close off the day.", null);
            }
            case "x" -> {
                answer(callbackId, null);
                edit(chatId, messageId, "OK — nothing recorded.", null);
            }
            default -> answer(callbackId, null);
        }
    }

    // ================================================================ who paid

    /** Sends (or edits into) the "who paid?" list. Returns the id of a newly sent message. */
    private Long askWhoPaid(long chatId, Long editMessageId, BigDecimal amount, String nameHint) {
        List<Job> candidates = matcher.candidates(amount, nameHint);
        List<List<Map<String, Object>>> rows = new ArrayList<>();
        for (Job job : candidates.subList(0, Math.min(MAX_CHOICES, candidates.size()))) {
            rows.add(List.of(button(label(job) + " · owes " + naira(balance(job)), payData(job, amount))));
        }
        rows.add(List.of(button("Someone else…", "o" + amt(amount)), button("Cancel", "x")));
        String who = amount == null ? "Who paid?" : "Who sent " + naira(amount) + "?";
        String text = candidates.isEmpty() ? "Nobody owes you anything right now. " + who : who;
        return sendOrEdit(chatId, editMessageId, text, Map.of("inline_keyboard", rows));
    }

    private void showSomeoneElse(long chatId, long messageId, BigDecimal amount) {
        String a = amt(amount);
        List<List<Map<String, Object>>> rows = List.of(
                List.of(button("🔍 Search by name, plate or phone", "s" + a)),
                List.of(button("📝 A quote that went ahead", "qs" + a)),
                List.of(button("⏸ Don't know — sort it out later", "pk" + a)),
                List.of(button("✖ Not a customer payment", "nc")),
                List.of(button("« Back", "w" + a)));
        edit(chatId, messageId, amount == null ? "Not on the list?" : "Not on the list? (" + naira(amount) + ")",
                Map.of("inline_keyboard", rows));
    }

    private void sendSearchResults(long chatId, String query, BigDecimal amount, String note) {
        List<Job> found = matcher.search(query);
        String a = amt(amount);
        List<List<Map<String, Object>>> rows = new ArrayList<>();
        for (Job job : found.subList(0, Math.min(MAX_CHOICES, found.size()))) {
            rows.add(List.of(button(label(job) + " · owes " + naira(balance(job)), payData(job, amount))));
        }
        rows.add(List.of(button("🔍 Search again", "s" + a), button("📝 A quote", "qs" + a)));
        rows.add(List.of(button("⏸ Sort it out later", "pk" + a), button("Cancel", "x")));
        String text = found.isEmpty()
                ? "Nobody who owes matches \"" + query + "\". Try another name, pick a quote, or put it aside "
                        + "and sort it out later."
                : found.size() == 1 ? "Is it this one?" : "Which one?";
        Long sent = send(chatId, text, Map.of("inline_keyboard", rows));
        if (sent != null && note != null) {
            notes.put(sent, note);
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
        rows.add(List.of(button("« Back", "w")));
        edit(chatId, messageId, label(job) + " owes " + naira(balance) + ". How much did they pay?",
                Map.of("inline_keyboard", rows));
    }

    private void recordAndConfirm(long chatId, Long messageId, Job job, BigDecimal amount, BigDecimal paidBefore,
                                  String extra) {
        if (amount.signum() <= 0) {
            send(chatId, "That amount needs to be more than zero.", null);
            return;
        }
        BigDecimal paidAfter = paidBefore.add(amount);
        jobService.recordPayment(job.getId(), paidAfter);
        Job updated = jobService.get(job.getId());
        String text = "✅ " + naira(amount) + " from " + label(updated) + " recorded. " + owesNow(updated)
                + (extra == null ? "" : "\n" + extra);
        Map<String, Object> undo = Map.of("inline_keyboard", List.of(List.of(
                button("↩️ Undo", "un:" + job.getId() + ":" + plain(paidBefore) + ":" + plain(paidAfter)))));
        sendOrEdit(chatId, messageId, text, undo);
    }

    // ================================================================ quotes that went ahead

    private void showQuotesWaiting(long chatId, long messageId, BigDecimal amount) {
        List<Quote> quotes = matcher.quotesWaiting(today());
        List<List<Map<String, Object>>> rows = new ArrayList<>();
        for (Quote quote : quotes.subList(0, Math.min(MAX_CHOICES, quotes.size()))) {
            String data = amount == null ? "q:" + quote.getId() : "qa:" + quote.getId() + ":" + plain(amount);
            rows.add(List.of(button(matcher.label(quote) + " · quoted " + naira(matcher.quotedTotal(quote)), data)));
        }
        rows.add(List.of(button("« Back", "o" + amt(amount))));
        edit(chatId, messageId, quotes.isEmpty() ? noQuotesText()
                        : "Which quote went ahead? It becomes a job at the quoted price.",
                Map.of("inline_keyboard", rows));
    }

    private void askHowMuchForQuote(long chatId, long messageId, Quote quote) {
        Optional<Job> job = matcher.jobFor(quote);
        if (job.isPresent()) {
            askHowMuch(chatId, messageId, job.get());
            return;
        }
        BigDecimal total = matcher.quotedTotal(quote);
        List<Map<String, Object>> quick = new ArrayList<>();
        quick.add(button("All " + naira(total), "qa:" + quote.getId() + ":" + plain(total)));
        BigDecimal half = total.divide(BigDecimal.valueOf(2), 0, RoundingMode.HALF_UP);
        if (half.signum() > 0 && half.compareTo(total) < 0) {
            quick.add(button("Half " + naira(half), "qa:" + quote.getId() + ":" + plain(half)));
        }
        edit(chatId, messageId, matcher.label(quote) + " was quoted " + naira(total) + ". How much did they pay?",
                Map.of("inline_keyboard", List.of(quick,
                        List.of(button("✏️ Type amount", "qt:" + quote.getId())),
                        List.of(button("« Back", "qs")))));
    }

    /**
     * A deposit on a quote: it goes ahead as a job at the quoted price, then
     * the payment is recorded on it. From a button, a quote that already has
     * money on it is left alone -- that's a double tap, not a second deposit.
     */
    private void recordQuoteDeposit(long chatId, Long messageId, boolean fromButton, Long quoteId, BigDecimal amount) {
        Quote quote = matcher.quote(quoteId);
        Optional<Job> existing = matcher.jobFor(quote);
        if (fromButton && existing.isPresent() && paid(existing.get()).signum() != 0) {
            edit(chatId, messageId, "That quote already has a payment on it — nothing changed. "
                    + "If this is another payment, tap 💰 and pick " + label(existing.get()) + ".", null);
            return;
        }
        Job job = existing.orElseGet(() -> matcher.acceptQuote(quoteId));
        String extra = existing.isPresent() ? null
                : "They're now an open job at the quoted " + naira(job.getCachedCharge())
                        + " — change it in the app if you agreed a different price.";
        recordAndConfirm(chatId, messageId, job, amount, paid(job), extra);
    }

    // ================================================================ put aside

    private void park(long chatId, Long messageId, BigDecimal amount, String note, Long sourceMessageId) {
        Optional<UnmatchedPayment> parked = matcher.park(amount, today(), note, sourceMessageId);
        if (parked.isEmpty()) {
            sendOrEdit(chatId, messageId, "Already put aside — nothing changed.", null);
            return;
        }
        sendOrEdit(chatId, messageId, "⏸ " + naira(amount) + " put aside. It isn't counted as paid by anyone yet — "
                        + "I'll ask who it was from when you close off the day.",
                Map.of("inline_keyboard", List.of(List.of(button("Sort it now", "um")))));
    }

    /** The oldest money still put aside, with who it might be from. */
    private void showNextPutAside(long chatId, Long messageId) {
        List<UnmatchedPayment> open = matcher.openUnmatched();
        if (open.isEmpty()) {
            sendOrEdit(chatId, messageId, "Nothing left to sort out. ✅", null);
            return;
        }
        UnmatchedPayment payment = open.get(0);
        List<Job> candidates = matcher.candidates(payment.getAmount(), PaymentMatchService.nameHint(payment.getNote()));
        List<List<Map<String, Object>>> rows = new ArrayList<>();
        for (Job job : candidates.subList(0, Math.min(6, candidates.size()))) {
            rows.add(List.of(button(label(job) + " · owes " + naira(balance(job)),
                    "mu:" + payment.getId() + ":" + job.getId())));
        }
        rows.add(List.of(button("📝 A quote that went ahead", "uq:" + payment.getId())));
        rows.add(List.of(button("✖ Not a customer payment", "nu:" + payment.getId()), button("Later", "ux")));
        String link = settings.link("/payments/unmatched");
        if (link != null) {
            rows.add(List.of(Map.of("text", "🔍 Search in the app", "url", link)));
        }
        String text = naira(payment.getAmount()) + " came in on " + payment.getReceivedOn().format(DAY)
                + (payment.getNote() == null ? "" : " (\"" + payment.getNote() + "\")") + ". Who was it from?"
                + (open.size() > 1 ? "\n" + (open.size() - 1) + " more after this." : "");
        sendOrEdit(chatId, messageId, text, Map.of("inline_keyboard", rows));
    }

    private void showQuotesForPutAside(long chatId, long messageId, Long unmatchedId) {
        List<Quote> quotes = matcher.quotesWaiting(today());
        List<List<Map<String, Object>>> rows = new ArrayList<>();
        for (Quote quote : quotes.subList(0, Math.min(MAX_CHOICES, quotes.size()))) {
            rows.add(List.of(button(matcher.label(quote) + " · quoted " + naira(matcher.quotedTotal(quote)),
                    "mq:" + unmatchedId + ":" + quote.getId())));
        }
        rows.add(List.of(button("« Back", "um")));
        edit(chatId, messageId, quotes.isEmpty() ? noQuotesText()
                : "Which quote went ahead? It becomes a job at the quoted price.", Map.of("inline_keyboard", rows));
    }

    private void afterSortingPutAside(long chatId, long messageId, String text) {
        int left = matcher.openUnmatched().size();
        edit(chatId, messageId, text + (left == 0 ? "" : "\n" + left + " more to sort out."),
                left == 0 ? null : Map.of("inline_keyboard", List.of(List.of(button("Next", "um")))));
    }

    private static String noQuotesText() {
        return "No quotes waiting for an answer from the last 30 days.";
    }

    // ================================================================ lists

    private void sendWhoOwes(long chatId) {
        List<Job> debtors = matcher.candidates(null, null);
        String owes = debtors.isEmpty() ? "Nobody owes you anything right now. 🎉" : whoOwesText(debtors);
        send(chatId, owes + putAsideLine(), Map.of("inline_keyboard", listButtons()));
    }

    // ================================================================ scheduled

    /** Morning list of who owes, plus money still put aside. Skipped when there's neither -- no news isn't worth a ping. */
    public void sendMorningDigest() {
        if (!settings.enabled() || settings.chatId() == null) {
            return;
        }
        List<Job> debtors = matcher.candidates(null, null);
        if (debtors.isEmpty() && matcher.openUnmatched().isEmpty()) {
            return;
        }
        String owes = debtors.isEmpty() ? "Nobody owes you anything." : whoOwesText(debtors);
        send(settings.chatId(), "Good morning. " + owes + putAsideLine(), Map.of("inline_keyboard", listButtons()));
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

    private String putAsideLine() {
        List<UnmatchedPayment> open = matcher.openUnmatched();
        if (open.isEmpty()) {
            return "";
        }
        return "\n\n⏸ " + naira(matcher.openUnmatchedTotal()) + " put aside still needs matching ("
                + open.size() + (open.size() == 1 ? " payment)." : " payments).");
    }

    private List<List<Map<String, Object>>> listButtons() {
        List<List<Map<String, Object>>> rows = new ArrayList<>();
        rows.add(List.of(button(PAYMENT_BUTTON, "w")));
        if (!matcher.openUnmatched().isEmpty()) {
            rows.add(List.of(button("⏸ Sort out money put aside", "um")));
        }
        return rows;
    }

    // ================================================================ reading amounts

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
        return PaymentMatchService.nameHint(text);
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
        return matcher.label(job);
    }

    private static String owesNow(Job job) {
        BigDecimal left = balance(job);
        return left.signum() > 0 ? "Still owes " + naira(left) + "."
                : left.signum() == 0 ? "Paid in full. 🎉" : "That's " + naira(left.negate()) + " more than they owed.";
    }

    private static String payData(Job job, BigDecimal amount) {
        return amount == null ? "j:" + job.getId() : "pa:" + job.getId() + ":" + plain(amount) + ":" + plain(paid(job));
    }

    private static String amt(BigDecimal amount) {
        return amount == null ? "" : ":" + plain(amount);
    }

    private static BigDecimal amountAt(String[] parts, int i) {
        return parts.length > i && !parts[i].isEmpty() ? new BigDecimal(parts[i]) : null;
    }

    private static LocalDate today() {
        return LocalDate.now();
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

    private static <V> Map<Long, V> remembering() {
        return Collections.synchronizedMap(new LinkedHashMap<>() {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, V> eldest) {
                return size() > REMEMBERED;
            }
        });
    }

    private void prompt(long chatId, String text, String placeholder, Prompt prompt) {
        Long promptId = send(chatId, text, Map.of("force_reply", true, "input_field_placeholder", placeholder));
        if (promptId != null) {
            prompts.put(promptId, prompt);
        }
    }

    private Long sendOrEdit(long chatId, Long messageId, String text, Map<String, Object> markup) {
        if (messageId != null) {
            edit(chatId, messageId, text, markup);
            return null;
        }
        return send(chatId, text, markup);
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
