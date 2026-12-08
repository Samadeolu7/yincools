package com.java.yincools.telegram;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * APP_TELEGRAM_BOT_TOKEN turns the bot on. APP_TELEGRAM_CHAT_ID is the one
 * chat (a group with Dad and the owner, or a direct chat) it talks to and
 * listens to -- every other chat is ignored, except that /start in an
 * unconfigured setup replies with that chat's id so it can be filled in.
 * APP_BASE_URL (https only) adds "open in the app" link buttons.
 */
@Component
public class TelegramSettings {

    private final String token;
    private final Long chatId;
    private final String baseUrl;

    public TelegramSettings(@Value("${app.telegram.bot-token:}") String token,
                            @Value("${app.telegram.chat-id:}") String chatId,
                            @Value("${app.base-url:}") String baseUrl) {
        this.token = StringUtils.hasText(token) ? token.trim() : null;
        this.chatId = StringUtils.hasText(chatId) ? Long.valueOf(chatId.trim()) : null;
        this.baseUrl = StringUtils.hasText(baseUrl) ? baseUrl.trim().replaceAll("/+$", "") : null;
    }

    public boolean enabled() {
        return token != null;
    }

    public String token() {
        return token;
    }

    public Long chatId() {
        return chatId;
    }

    /** Link to a page of the app, or null when no https base URL is configured (Telegram rejects other URLs). */
    public String link(String path) {
        return baseUrl != null && baseUrl.startsWith("https://") ? baseUrl + path : null;
    }
}
