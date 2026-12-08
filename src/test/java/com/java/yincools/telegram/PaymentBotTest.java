package com.java.yincools.telegram;

import com.java.yincools.domain.CustomerService;
import com.java.yincools.domain.DayCloseService;
import com.java.yincools.domain.InsightService;
import com.java.yincools.domain.JobService;
import com.java.yincools.domain.LedgerService;
import com.java.yincools.domain.VehicleService;
import com.java.yincools.domain.model.Job;
import com.java.yincools.domain.model.WorkType;
import com.java.yincools.persistence.CustomerRepository;
import com.java.yincools.persistence.JobRepository;
import com.java.yincools.persistence.LedgerRepository;
import com.java.yincools.persistence.VehicleRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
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

    private JobService jobService;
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
        jobService = new JobService(jobRepository, new CustomerService(customerRepository), ledgerService,
                new VehicleService(vehicleRepository));
        telegram = new FakeTelegram();
        bot = newBot(new TelegramSettings("token", String.valueOf(CHAT), ""));
    }

    private PaymentBot newBot(TelegramSettings settings) {
        return new PaymentBot(telegram, settings, new InsightService(ledgerRepository, jobRepository), jobService,
                mock(DayCloseService.class));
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
        bot.handle(JSON.readTree("{\"update_id\":" + (++updateId) + ",\"callback_query\":{\"id\":\"cb" + updateId
                + "\",\"data\":\"" + data + "\",\"message\":{\"message_id\":42,\"chat\":{\"id\":" + CHAT + "}}}}"));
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
}
