package com.java.yincools.telegram;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** The bot's two daily messages, on Lagos time. Both are no-ops unless the bot is configured. */
@Configuration
@EnableScheduling
public class TelegramSchedule {

    private final PaymentBot bot;

    public TelegramSchedule(PaymentBot bot) {
        this.bot = bot;
    }

    @Scheduled(cron = "${app.telegram.morning-cron:0 30 8 * * *}", zone = "${app.zone:Africa/Lagos}")
    public void morning() {
        bot.sendMorningDigest();
    }

    @Scheduled(cron = "${app.telegram.close-cron:0 0 16 * * *}", zone = "${app.zone:Africa/Lagos}")
    public void closeReminder() {
        bot.sendCloseReminder();
    }
}
