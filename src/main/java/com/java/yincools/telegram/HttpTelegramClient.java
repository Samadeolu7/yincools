package com.java.yincools.telegram;

import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Real Bot API client. The token lives only in the request path, never in logs or messages. */
@Component
public class HttpTelegramClient implements TelegramClient {

    private final TelegramSettings settings;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;

    public HttpTelegramClient(TelegramSettings settings, ObjectMapper objectMapper) {
        this.settings = settings;
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(10_000);
        // Long polling holds getUpdates open for up to TelegramPoller.POLL_SECONDS.
        factory.setReadTimeout((TelegramPoller.POLL_SECONDS + 15) * 1000);
        this.restClient = RestClient.builder().requestFactory(factory).baseUrl("https://api.telegram.org").build();
    }

    @Override
    public JsonNode call(String method, Map<String, Object> payload) {
        String body = restClient.post()
                .uri("/bot{token}/{method}", settings.token(), method)
                .contentType(MediaType.APPLICATION_JSON)
                .body(objectMapper.writeValueAsString(payload))
                // Telegram answers errors as 4xx with {"ok":false,"description":...}; read it either way.
                .exchange((req, res) -> new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8));
        JsonNode response = objectMapper.readTree(body == null ? "{}" : body);
        if (!response.path("ok").asBoolean(false)) {
            throw new IllegalStateException("Telegram " + method + " failed: " + response.path("description").asString(""));
        }
        return response.path("result");
    }
}
