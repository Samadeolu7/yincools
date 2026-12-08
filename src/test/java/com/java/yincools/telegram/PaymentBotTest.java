package com.java.yincools.telegram;

import com.java.yincools.domain.CustomerService;
import com.java.yincools.domain.DayCloseService;
import com.java.yincools.domain.InsightService;
import com.java.yincools.domain.JobService;
import com.java.yincools.domain.LedgerService;
import com.java.yincools.domain.PaymentMatchService;
import com.java.yincools.domain.QuotePartLine;
import com.java.yincools.domain.QuoteService;
import com.java.yincools.domain.VehicleService;
import com.java.yincools.domain.model.EntryType;
import com.java.yincools.domain.model.Job;
import com.java.yincools.domain.model.Quote;
import com.java.yincools.domain.model.UnmatchedPayment;
import com.java.yincools.domain.model.WorkType;
import com.java.yincools.persistence.CustomerRepository;
import com.java.yincools.persistence.JobRepository;
import com.java.yincools.persistence.LedgerRepository;
import com.java.yincools.persistence.QuoteItemRepository;
import com.java.yincools.persistence.QuoteRepository;
import com.java.yincools.persistence.UnmatchedPaymentRepository;
import com.java.yincools.persistence.VehicleRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

@DataJpaTest
class PaymentBotTest {

    private static final long CHAT = -100123L;
    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired private JobRepository jobRepository;
    @Autowired private CustomerRepository customerRepository;
    @Autowired private VehicleRepository vehicleRepository;
    @Autowired private LedgerRepository ledgerRepository;
    @Autowired private QuoteRepository quoteRepository;
    @Autowired private QuoteItemRepository quoteItemRepository;
    @Autowired private UnmatchedPaymentRepository unmatchedRepository;

    private JobService jobService;
    private QuoteService quoteService;
    private PaymentMatchService matcher;
    private FakeTelegram telegram;
    private PaymentBot bot;
    private int updateId;

    /** Records every Bot API call; sendMessage returns increasing message ids. */
    static class FakeTelegram implements TelegramClient {
        final List<Map.Entry<String, Map<String, Object>>> calls = new ArrayList<>();
        long nextMessageId = 500;

        @Override
        public JsonNode call(String method, Map<String, Object> payload) {
            calls.add(Map.entry(method, payload));
            return method.equals("sendMessage")
                    ? JSON.readTree("{\"message_id\":" + (nextMessageId++) + "}")
                    : JSON.readTree("true");
        }

        Map<String, Object> last(String method) {
            for (int i = calls.size() - 1; i >= 0; i--) {
                if (calls.get(i).getKey().equals(method)) {
                    return calls.get(i).getValue();
                }
            }
            throw new AssertionError("no " + method + " call");
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> buttons(String method) {
            Map<String, Object> markup = (Map<String, Object>) last(method).get("reply_markup");
            List<Map<String, Object>> flat = new ArrayList<>();
            ((List<List<Map<String, Object>>>) markup.get("inline_keyboard")).forEach(flat::addAll);
            return flat;
        }

        String callbackFor(String method, String buttonTextStart) {
            return buttons(method).stream()
                    .filter(b -> ((String) b.get("text")).startsWith(buttonTextStart))
                    .map(b -> (String) b.get("callback_data"))
                    .findFirst().orElseThrow(() -> new AssertionError("no button " + buttonTextStart));
        }
    }

    @BeforeEach
    void setUp() {
        LedgerService ledgerService = new LedgerService(ledgerRepository, jobRepository);
        CustomerService customerService = new CustomerService(customerRepository);
        VehicleService vehicleService = new VehicleService(vehicleRepository);
        jobService = new JobService(jobRepository, customerService, ledgerService, vehicleService);
        quoteService = new QuoteService(quoteRepository, quoteItemRepository, customerService, vehicleService, jobService);
        matcher = new PaymentMatchService(new InsightService(ledgerRepository, jobRepository), jobService, quoteService,
                quoteRepository, customerService, vehicleService, unmatchedRepository);
        telegram = new FakeTelegram();
        bot = newBot(new TelegramSettings("token", String.valueOf(CHAT), ""));
    }

    private PaymentBot newBot(TelegramSettings settings) {
        return new PaymentBot(telegram, settings, jobService, mock(DayCloseService.class), matcher);
    }

    private Job owing(String name, String car, long charge, long paid) {
        return jobService.createJob(name, "080" + Math.abs(name.hashCode()), null, car, null, null,
                WorkType.COMPRESSOR, BigDecimal.valueOf(charge), BigDecimal.ZERO, null, BigDecimal.valueOf(paid));
    }

    private void message(long chatId, String text) {
        bot.handle(JSON.readTree("{\"update_id\":" + (++updateId) + ",\"message\":{\"message_id\":" + (++updateId)
                + ",\"chat\":{\"id\":" + chatId + "},\"text\":" + JSON.writeValueAsString(text) + "}}"));
    }

    private void reply(long toMessageId, String text) {
        bot.handle(JSON.readTree("{\"update_id\":" + (++updateId) + ",\"message\":{\"message_id\":" + (++updateId)
                + ",\"chat\":{\"id\":" + CHAT + "},\"text\":" + JSON.writeValueAsString(text)
                + ",\"reply_to_message\":{\"message_id\":" + toMessageId + "}}}"));
    }

    private void tap(String data) {
        tapOn(42, data);
    }

    /** A tap on a button of a particular message (the bot remembers things by message id). */
    private void tapOn(long messageId, String data) {
        bot.handle(JSON.readTree("{\"update_id\":" + (++updateId) + ",\"callback_query\":{\"id\":\"cb" + updateId
                + "\",\"data\":\"" + data + "\",\"message\":{\"message_id\":" + messageId
                + ",\"chat\":{\"id\":" + CHAT + "}}}}"));
    }

    private BigDecimal balance(Job job) {
        return jobRepository.findById(job.getId()).orElseThrow().getCachedBalance();
    }

    @Test
    void unconfiguredChatGetsItsIdOnStartAndOtherChatsAreIgnored() {
        bot = newBot(new TelegramSettings("token", "", ""));
        message(777, "/start");
        assertThat((String) telegram.last("sendMessage").get("text")).contains("APP_TELEGRAM_CHAT_ID=777");

        bot = newBot(new TelegramSettings("token", String.valueOf(CHAT), ""));
        telegram.calls.clear();
        owing("Bode", "Camry", 90000, 0);
        message(999, PaymentBot.PAYMENT_BUTTON);
        assertThat(telegram.calls).isEmpty();
    }

    @Test
    void tapThroughPaymentRecordsItAndUndoPutsItBack() {
        Job older = owing("Chidi", "Accord", 40000, 0);
        Job bode = owing("Bode", "Camry", 90000, 10000);

        message(CHAT, PaymentBot.PAYMENT_BUTTON);
        List<Map<String, Object>> choices = telegram.buttons("sendMessage");
        assertThat((String) choices.get(0).get("text")).startsWith("Bode — Camry · owes ₦80,000");
        assertThat((String) choices.get(1).get("text")).startsWith("Chidi");

        tap((String) choices.get(0).get("callback_data"));
        assertThat((String) telegram.last("editMessageText").get("text")).contains("owes ₦80,000");

        tap(telegram.callbackFor("editMessageText", "Half"));
        assertThat(balance(bode)).isEqualByComparingTo("40000");
        assertThat((String) telegram.last("editMessageText").get("text"))
                .isEqualTo("✅ ₦40,000 from Bode — Camry recorded. Still owes ₦40,000.");

        tap(telegram.callbackFor("editMessageText", "↩️ Undo"));
        assertThat(balance(bode)).isEqualByComparingTo("80000");
        assertThat(balance(older)).isEqualByComparingTo("40000");
    }

    @Test
    void aDoubleTapDoesNotRecordTheSamePaymentTwice() {
        Job bode = owing("Bode", "Camry", 90000, 0);
        message(CHAT, PaymentBot.PAYMENT_BUTTON);
        tap((String) telegram.buttons("sendMessage").get(0).get("callback_data"));
        String all = telegram.callbackFor("editMessageText", "All");

        tap(all);
        tap(all);

        assertThat(balance(bode)).isEqualByComparingTo("0");
        assertThat(jobRepository.findById(bode.getId()).orElseThrow().getCachedPaid()).isEqualByComparingTo("90000");
        assertThat((String) telegram.last("answerCallbackQuery").get("text")).contains("Already recorded");
    }

    @Test
    void typingAnAmountSuggestsWhoItIsFromNameFirstThenExactBalance() {
        owing("Chidi", "Accord", 20000, 0);
        owing("Funke", "Lexus", 50000, 0);
        owing("Bode", "Camry", 90000, 0);

        message(CHAT, "20k");
        assertThat(telegram.buttons("sendMessage").get(0).get("text").toString()).startsWith("Chidi");
        assertThat((String) telegram.last("sendMessage").get("text")).isEqualTo("Who sent ₦20,000?");

        message(CHAT, "Bode paid 20,000");
        List<Map<String, Object>> choices = telegram.buttons("sendMessage");
        assertThat(choices.get(0).get("text").toString()).startsWith("Bode");

        tap((String) choices.get(0).get("callback_data"));
        assertThat((String) telegram.last("editMessageText").get("text")).contains("₦20,000 from Bode").contains("Still owes ₦70,000");
    }

    @Test
    void typeAmountAsksForAReplyAndRecordsIt() {
        Job bode = owing("Bode", "Camry", 90000, 0);
        message(CHAT, "/paid");
        tap((String) telegram.buttons("sendMessage").get(0).get("callback_data"));
        tap(telegram.callbackFor("editMessageText", "✏️"));
        long promptId = telegram.nextMessageId - 1;
        assertThat(telegram.last("sendMessage").get("reply_markup")).isInstanceOf(Map.class);

        reply(promptId, "not a number");
        assertThat(balance(bode)).isEqualByComparingTo("90000");

        reply(promptId, "₦35,000");
        assertThat(balance(bode)).isEqualByComparingTo("55000");
    }

    @Test
    void morningDigestListsDebtorsAndIsSkippedWhenNobodyOwes() {
        bot.sendMorningDigest();
        assertThat(telegram.calls).isEmpty();

        owing("Bode", "Camry", 90000, 0);
        owing("Chidi", "Accord", 40000, 40000);
        bot.sendMorningDigest();

        String text = (String) telegram.last("sendMessage").get("text");
        assertThat(text).contains("Bode — Camry — ₦90,000").doesNotContain("Chidi").contains("Total: ₦90,000");
    }

    @Test
    void parsesTheWaysAmountsGetTyped() {
        assertThat(PaymentBot.parseAmount("20000")).isEqualByComparingTo("20000");
        assertThat(PaymentBot.parseAmount("20,000")).isEqualByComparingTo("20000");
        assertThat(PaymentBot.parseAmount("₦20k")).isEqualByComparingTo("20000");
        assertThat(PaymentBot.parseAmount("1.5m")).isEqualByComparingTo("1500000");
        assertThat(PaymentBot.parseAmount("Bode paid 35000 today")).isEqualByComparingTo("35000");
        assertThat(PaymentBot.parseAmount("hello")).isNull();
        assertThat(PaymentBot.parseAmount("0")).isNull();
        assertThat(PaymentBot.nameHint("Bode paid 20,000")).isEqualTo("Bode paid");
    }

    @Test
    void unpromptedChatOnlyCountsAsAPaymentWhenTheAmountIsClear() {
        assertThat(PaymentBot.amountInChat("20000")).isEqualByComparingTo("20000");
        assertThat(PaymentBot.amountInChat("20k")).isEqualByComparingTo("20000");
        assertThat(PaymentBot.amountInChat("Bode paid 35,000")).isEqualByComparingTo("35000");
        assertThat(PaymentBot.amountInChat("N15000 from Chidi")).isEqualByComparingTo("15000");
        // the year isn't the amount when one number is clearly money
        assertThat(PaymentBot.amountInChat("Camry 2015 paid 20k")).isEqualByComparingTo("20000");

        assertThat(PaymentBot.amountInChat("see you at 3")).isNull();
        assertThat(PaymentBot.amountInChat("Camry 2015 is ready")).isNull();
        assertThat(PaymentBot.amountInChat("paid 20000 and 15000")).as("ambiguous").isNull();
        assertThat(PaymentBot.amountInChat("bring 2kg of gas")).isNull();
        assertThat(PaymentBot.amountInChat("paid 50")).as("too small to be a payment").isNull();
    }

    // ------------------------------------------------------------ someone else

    private long lastSentId() {
        return telegram.nextMessageId - 1;
    }

    private Quote quote(String name, String car, long amount) {
        return quoteService.createQuote(name, "080" + Math.abs(name.hashCode()), null, car, null, null,
                WorkType.COMPRESSOR, List.of(new QuotePartLine("Compressor", BigDecimal.valueOf(amount))));
    }

    @Test
    void searchFindsSomeoneWhoIsNotInTheFirstEight() {
        Job tunde = owing("Tunde", "Peugeot", 30000, 0);
        for (int i = 0; i < 9; i++) {
            owing("Customer" + i, "Car" + i, 50000 + i, 0);
        }
        message(CHAT, PaymentBot.PAYMENT_BUTTON);
        long question = lastSentId();
        assertThat(telegram.buttons("sendMessage")).noneMatch(b -> b.get("text").toString().startsWith("Tunde"));

        tapOn(question, "o");
        tapOn(question, telegram.callbackFor("editMessageText", "🔍"));
        reply(lastSentId(), "tunde");

        assertThat((String) telegram.last("sendMessage").get("text")).isEqualTo("Is it this one?");
        tapOn(lastSentId(), telegram.callbackFor("sendMessage", "Tunde"));
        tapOn(lastSentId(), telegram.callbackFor("editMessageText", "All"));
        assertThat(balance(tunde)).isEqualByComparingTo("0");
    }

    @Test
    void searchMatchesPhoneNumbersAndSaysSoWhenNobodyMatches() {
        Job bode = jobService.createJob("Bode", "08031234567", null, "Camry", null, null,
                WorkType.COMPRESSOR, BigDecimal.valueOf(90000), BigDecimal.ZERO, null, BigDecimal.ZERO);
        owing("Chidi", "Accord", 40000, 0);

        message(CHAT, "20k");
        tapOn(lastSentId(), "s:20000");
        reply(lastSentId(), "0803 123 4567");
        List<Map<String, Object>> found = telegram.buttons("sendMessage");
        assertThat(found.get(0).get("text").toString()).startsWith("Bode");
        assertThat(found.get(0).get("callback_data")).isEqualTo("pa:" + bode.getId() + ":20000:0");

        tapOn(lastSentId(), "s:20000");
        reply(lastSentId(), "Zainab");
        assertThat((String) telegram.last("sendMessage").get("text")).startsWith("Nobody who owes matches \"Zainab\"");
    }

    @Test
    void aDepositOnAWaitingQuoteTurnsItIntoAJobAtTheQuotedPrice() {
        Quote quote = quote("Funke", "Lexus", 60000);
        message(CHAT, "20k");
        long question = lastSentId();
        tapOn(question, "o:20000");
        tapOn(question, telegram.callbackFor("editMessageText", "📝"));
        String pick = telegram.callbackFor("editMessageText", "Funke");
        assertThat(pick).isEqualTo("qa:" + quote.getId() + ":20000");

        tapOn(question, pick);
        Job job = jobRepository.findById(quoteRepository.findById(quote.getId()).orElseThrow().getConvertedToJobId())
                .orElseThrow();
        assertThat(job.getCachedCharge()).isEqualByComparingTo("60000");
        assertThat(job.getCachedPaid()).isEqualByComparingTo("20000");
        assertThat((String) telegram.last("editMessageText").get("text"))
                .contains("Still owes ₦40,000").contains("open job at the quoted ₦60,000");

        tapOn(question, pick); // double tap
        assertThat(jobRepository.findById(job.getId()).orElseThrow().getCachedPaid()).isEqualByComparingTo("20000");
    }

    @Test
    void putAsideKeepsItOutOfEveryBalanceUntilMatchedThenDatesItTheDayItCameIn() {
        Job bode = owing("Bode", "Camry", 90000, 0);
        message(CHAT, "20k from Mrs Adeyemi");
        long question = lastSentId();
        tapOn(question, "o:20000");
        tapOn(question, "pk:20000");
        tapOn(question, "pk:20000"); // double tap

        List<UnmatchedPayment> open = matcher.openUnmatched();
        assertThat(open).hasSize(1);
        assertThat(open.get(0).getAmount()).isEqualByComparingTo("20000");
        assertThat(open.get(0).getNote()).isEqualTo("20k from Mrs Adeyemi");
        assertThat(ledgerRepository.findByType(EntryType.PAYMENT)).isEmpty();
        assertThat(balance(bode)).isEqualByComparingTo("90000");

        // it came in yesterday; he sorts it out this morning
        open.get(0).setReceivedOn(LocalDate.now().minusDays(1));
        unmatchedRepository.save(open.get(0));
        bot.sendMorningDigest();
        assertThat((String) telegram.last("sendMessage").get("text")).contains("⏸ ₦20,000 put aside still needs matching");
        long digest = lastSentId();
        tapOn(digest, "um");
        assertThat((String) telegram.last("editMessageText").get("text"))
                .startsWith("₦20,000 came in on").contains("(\"20k from Mrs Adeyemi\")");
        String matchIt = telegram.callbackFor("editMessageText", "Bode");

        tapOn(digest, matchIt);
        assertThat(balance(bode)).isEqualByComparingTo("70000");
        assertThat(ledgerRepository.findByType(EntryType.PAYMENT)).singleElement()
                .satisfies(e -> assertThat(e.getDate()).isEqualTo(LocalDate.now().minusDays(1)));
        assertThat(matcher.openUnmatched()).isEmpty();

        tapOn(digest, matchIt); // double tap
        assertThat(balance(bode)).isEqualByComparingTo("70000");
        assertThat((String) telegram.last("answerCallbackQuery").get("text")).contains("Already sorted");
    }

    @Test
    void putAsideWithoutAnAmountAsksForIt() {
        owing("Bode", "Camry", 90000, 0);
        message(CHAT, PaymentBot.PAYMENT_BUTTON);
        long question = lastSentId();
        tapOn(question, "o");
        tapOn(question, "pk");
        reply(lastSentId(), "15k");

        assertThat(matcher.openUnmatched()).singleElement()
                .satisfies(p -> assertThat(p.getAmount()).isEqualByComparingTo("15000"));
    }

    @Test
    void putAsideMoneyCanTurnOutNotToBeACustomerPayment() {
        Job bode = owing("Bode", "Camry", 90000, 0);
        matcher.park(BigDecimal.valueOf(5000), LocalDate.now(), "refund from Musa", null);
        message(CHAT, PaymentBot.OWED_BUTTON);
        long list = lastSentId();
        tapOn(list, "um");
        tapOn(list, telegram.callbackFor("editMessageText", "✖"));

        assertThat(matcher.openUnmatched()).isEmpty();
        assertThat(balance(bode)).isEqualByComparingTo("90000");
        assertThat(ledgerRepository.findByType(EntryType.PAYMENT)).isEmpty();
    }

    @Test
    void notACustomerPaymentRecordsNothing() {
        Job bode = owing("Bode", "Camry", 90000, 0);
        message(CHAT, "20k");
        tapOn(lastSentId(), "o:20000");
        tap("nc");
        assertThat(balance(bode)).isEqualByComparingTo("90000");
        assertThat(matcher.openUnmatched()).isEmpty();
    }

    @Test
    void morningDigestStillComesWhenOnlyMoneyIsPutAside() {
        matcher.park(BigDecimal.valueOf(5000), LocalDate.now(), null, null);
        bot.sendMorningDigest();
        assertThat((String) telegram.last("sendMessage").get("text"))
                .contains("Nobody owes you anything").contains("₦5,000 put aside");
    }
}
