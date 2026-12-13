package com.java.yincools.telegram;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class HttpTelegramClientTest {

    private static final String TOKEN = "123456:SECRET-token_value";

    @Test
    void aNetworkFailureNeverCarriesTheTokenInItsMessageOrCauses() {
        TelegramSettings settings = new TelegramSettings(TOKEN, "42", null);
        // Nothing listens on port 1, so this fails the way a dropped connection would.
        HttpTelegramClient client = new HttpTelegramClient(settings, JsonMapper.builder().build(), "http://127.0.0.1:1");

        Throwable thrown = catchThrowable(() -> client.call("getUpdates", Map.of()));

        assertThat(thrown).isNotNull();
        for (Throwable t = thrown; t != null; t = t.getCause()) {
            assertThat(String.valueOf(t.getMessage())).doesNotContain("SECRET").doesNotContain("123456");
            assertThat(t.toString()).doesNotContain("SECRET");
        }
        assertThat(thrown.getMessage()).startsWith("Telegram getUpdates failed");
    }

    @Test
    void scrubRemovesPlainAndUrlEncodedToken() {
        HttpTelegramClient client = new HttpTelegramClient(new TelegramSettings(TOKEN, null, null),
                JsonMapper.builder().build(), "http://127.0.0.1:1");

        assertThat(client.scrub("POST /bot" + TOKEN + "/x")).isEqualTo("POST /bot<token>/x");
        assertThat(client.scrub("POST /bot123456%3ASECRET-token_value/x")).isEqualTo("POST /bot<token>/x");
    }
}
