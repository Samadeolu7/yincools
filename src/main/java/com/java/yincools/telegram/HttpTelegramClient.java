package com.java.yincools.telegram;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Real Bot API client. The token lives only in the request path; every error leaving here is scrubbed of it. */
@Component
public class HttpTelegramClient implements TelegramClient {

    private final TelegramSettings settings;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;

    @Autowired
    public HttpTelegramClient(TelegramSettings settings, ObjectMapper objectMapper) {
        this(settings, objectMapper, "https://api.telegram.org");
    }

    HttpTelegramClient(TelegramSettings settings, ObjectMapper objectMapper, String baseUrl) {
        this.settings = settings;
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(10_000);
        // Long polling holds getUpdates open for up to TelegramPoller.POLL_SECONDS.
        factory.setReadTimeout((TelegramPoller.POLL_SECONDS + 15) * 1000);
        this.restClient = RestClient.builder().requestFactory(factory).baseUrl(baseUrl).build();
    }

    @Override
    public JsonNode call(String method, Map<String, Object> payload) {
        String body;
        try {
            body = restClient.post()
                    .uri("/bot{token}/{method}", settings.token(), method)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(objectMapper.writeValueAsString(payload))
                    // Telegram answers errors as 4xx with {"ok":false,"description":...}; read it either way.
                    .exchange((req, res) -> new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            // RestClient's messages quote the full URL, token and all ("I/O error on POST request for
            // https://api.telegram.org/bot<token>/getUpdates: ..."). Rethrow without the URL or the cause
            // chain so nothing that logs this can leak the token.
            throw new IllegalStateException("Telegram " + method + " failed: " + scrub(describe(e)));
        }
        JsonNode response = objectMapper.readTree(body == null ? "{}" : body);
        if (!response.path("ok").asBoolean(false)) {
            throw new IllegalStateException("Telegram " + method + " failed: "
                    + scrub(response.path("description").asString("")));
        }
        return response.path("result");
    }

    /** The innermost cause's type and message -- e.g. "SocketTimeoutException: Read timed out". */
    private static String describe(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getClass().getSimpleName() + (root.getMessage() == null ? "" : ": " + root.getMessage());
    }

    String scrub(String text) {
        String token = settings.token();
        if (text == null || token == null || token.isEmpty()) {
            return text;
        }
        return text.replace(token, "<token>").replace(token.replace(":", "%3A"), "<token>");
    }
}
