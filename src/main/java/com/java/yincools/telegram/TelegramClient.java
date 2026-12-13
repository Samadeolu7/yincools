package com.java.yincools.telegram;

import tools.jackson.databind.JsonNode;

import java.util.Map;

/**
 * The Telegram Bot API, reduced to the one shape every method shares: POST a
 * JSON payload to /bot<token>/<method>, get back {"ok":true,"result":...}.
 * An interface so PaymentBot can be tested without the network.
 */
public interface TelegramClient {

    /** Calls a Bot API method and returns its "result" node; throws if Telegram says ok=false. */
    JsonNode call(String method, Map<String, Object> payload);
}
