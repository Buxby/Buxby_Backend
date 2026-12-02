package com.buxby.buxby_backend.ai;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class GeminiClientTest {

    @Test
    void invalidKeyStopsFallback() {
        GeminiClient.ErrorReason reason = GeminiClient.errorReason("""
                {"error":{"code":400,"message":"API key not valid. Please pass a valid API key.",
                "status":"INVALID_ARGUMENT","details":[{"@type":"type.googleapis.com/google.rpc.ErrorInfo",
                "reason":"API_KEY_INVALID","domain":"googleapis.com"}]}}""");

        assertThat(reason.keyError()).isTrue();
        assertThat(reason.label()).isEqualTo(
                "/INVALID_ARGUMENT/API_KEY_INVALID (API key not valid. Please pass a valid API key.)");
    }

    @Test
    void otherBadRequestTriesNextModel() {
        // 일일 한도 초과처럼 모델마다 따로인 거부는 키 오류가 아니다
        GeminiClient.ErrorReason reason = GeminiClient.errorReason("""
                {"error":{"code":400,"message":"Quota exceeded for metric: generate_content_free_tier_requests",
                "status":"FAILED_PRECONDITION"}}""");

        assertThat(reason.keyError()).isFalse();
        assertThat(reason.status()).isEqualTo("FAILED_PRECONDITION");
        assertThat(reason.reason()).isNull();
    }

    @Test
    void longMessageIsShortened() {
        String longText = "a ".repeat(200);
        GeminiClient.ErrorReason reason = GeminiClient.errorReason(
                "{\"error\":{\"code\":400,\"message\":\"" + longText + "\"}}");

        assertThat(reason.message()).hasSize(161).endsWith("…");
    }

    @Test
    void nonJsonBodyIsIgnored() {
        GeminiClient.ErrorReason reason = GeminiClient.errorReason("<html>Bad Request</html>");

        assertThat(reason.keyError()).isFalse();
        assertThat(reason.label()).isEmpty();
        assertThat(GeminiClient.errorReason(null).label()).isEmpty();
    }

    private static GeminiClient client(String key, String proxyUrl, String secret) {
        return new GeminiClient(new com.fasterxml.jackson.databind.ObjectMapper(), key,
                "gemini-3.5-flash", "gemini-flash-lite-latest", proxyUrl, secret);
    }

    @Test
    void directCallsGoogle() {
        GeminiClient gemini = client("key", "", "");
        assertThat(gemini.usesProxy()).isFalse();
        assertThat(gemini.configured()).isTrue();
        assertThat(gemini.endpoint("gemini-3.5-flash").toString())
                .isEqualTo("https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash:generateContent");
    }

    @Test
    void proxyNeedsOnlySecret() {
        GeminiClient gemini = client("", "https://buxby.vercel.app/api/gemini-proxy", "secret");
        assertThat(gemini.usesProxy()).isTrue();
        assertThat(gemini.configured()).isTrue();
        assertThat(gemini.endpoint("gemini-flash-lite-latest").toString())
                .isEqualTo("https://buxby.vercel.app/api/gemini-proxy?model=gemini-flash-lite-latest");

        assertThat(client("key", "https://buxby.vercel.app/api/gemini-proxy", "").configured()).isFalse();
    }
}
