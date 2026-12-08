package com.java.yincools.telegram;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Long-polls Telegram for messages and button taps (getUpdates) on one
 * background thread, instead of a webhook -- no inbound endpoint to secure,
 * and it works the same on a laptop as on the server. Only runs when
 * APP_TELEGRAM_BOT_TOKEN is set.
 */
@Component
public class TelegramPoller {

    static final int POLL_SECONDS = 30;
    private static final Logger log = LoggerFactory.getLogger(TelegramPoller.class);

    private final TelegramClient client;
    private final TelegramSettings settings;
    private final PaymentBot bot;
    private volatile boolean running;
    private Thread thread;

    public TelegramPoller(TelegramClient client, TelegramSettings settings, PaymentBot bot) {
        this.client = client;
        this.settings = settings;
        this.bot = bot;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!settings.enabled() || running) {
            return;
        }
        running = true;
        thread = new Thread(this::loop, "telegram-poller");
        thread.setDaemon(true);
        thread.start();
        log.info("Telegram bot started{}", settings.chatId() == null
                ? " -- no APP_TELEGRAM_CHAT_ID yet; send /start to the bot to get it" : "");
    }

    @PreDestroy
    public void stop() {
        running = false;
        if (thread != null) {
            thread.interrupt();
        }
    }

    private void loop() {
        long offset = 0;
        try {
            // getUpdates refuses to run while a webhook is set.
            client.call("deleteWebhook", Map.of());
        } catch (RuntimeException e) {
            log.warn("Telegram deleteWebhook failed: {}", e.getMessage());
        }
        while (running) {
            try {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("offset", offset);
                payload.put("timeout", POLL_SECONDS);
                payload.put("allowed_updates", List.of("message", "callback_query"));
                JsonNode updates = client.call("getUpdates", payload);
                for (JsonNode update : updates) {
                    offset = update.path("update_id").asLong() + 1;
                    bot.handle(update);
                }
            } catch (RuntimeException e) {
                if (!running) {
                    return;
                }
                log.warn("Telegram polling failed, retrying shortly: {}", e.getMessage());
                try {
                    Thread.sleep(5_000);
                } catch (InterruptedException interrupted) {
                    return;
                }
            }
        }
    }
}
