package com.buxby.buxby_backend.ai;

import com.buxby.buxby_backend.HttpClients;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Gemini generateContent 호출. 기본 모델이 혼잡(429/503)하거나 응답이 없거나 사라졌으면(404)
 * 다음 모델로 넘어간다. Gemini는 혼잡할 때 같은 모델을 다시 불러도 대부분 다시 실패해서
 * 같은 모델 재시도 대신 가벼운 모델로 바로 바꾼다.
 * 400도 모델마다 따로인 거부(일일 한도 초과, 모델이 받지 않는 설정 등)일 수 있어 다음 모델로 넘어간다.
 * 단 API 키 문제는 어느 모델이든 같으므로 바로 실패한다.
 *
 * gemini.proxy-url이 있으면 Google 대신 중계 서버(프론트 Vercel 함수 api/gemini-proxy.js)로 보낸다.
 * Google이 Render 싱가포르 서버 요청을 "지원하지 않는 위치"로 거부해서 미국에서 대신 보내게 한다.
 * 중계 서버가 API 키를 갖고 있고, 여기서는 나눠 가진 비밀 값(gemini.proxy-secret)만 보낸다.
 */
@Component
public class GeminiClient {

    private static final Logger log = LoggerFactory.getLogger(GeminiClient.class);
    private static final Set<Integer> TRY_NEXT_MODEL = Set.of(400, 404, 429, 500, 502, 503, 504);
    // 어느 모델로 바꿔도 같은 결과인 키 오류 (Gemini 오류 응답 details[].reason)
    private static final Set<String> KEY_ERRORS = Set.of(
            "API_KEY_INVALID", "API_KEY_EXPIRED", "API_KEY_SERVICE_BLOCKED", "API_KEY_HTTP_REFERRER_BLOCKED");

    private final RestClient client = HttpClients.create(HttpClients.AI_READ_TIMEOUT);
    private final ObjectMapper mapper;
    private final String apiKey;
    private final List<String> models;
    private final String proxyUrl;
    private final String proxySecret;

    public GeminiClient(
            ObjectMapper mapper,
            @Value("${gemini.api.key:}") String apiKey,
            @Value("${gemini.model:gemini-3.5-flash}") String model,
            @Value("${gemini.fallback-models:}") String fallbackModels,
            @Value("${gemini.proxy-url:}") String proxyUrl,
            @Value("${gemini.proxy-secret:}") String proxySecret
    ) {
        this.mapper = mapper;
        this.apiKey = apiKey == null ? "" : apiKey;
        this.proxyUrl = proxyUrl == null ? "" : proxyUrl.trim();
        this.proxySecret = proxySecret == null ? "" : proxySecret.trim();
        Set<String> ordered = new LinkedHashSet<>();
        ordered.add(model.trim());
        for (String m : fallbackModels.split(",")) {
            if (!m.isBlank()) ordered.add(m.trim());
        }
        this.models = List.copyOf(ordered);
    }

    public boolean configured() {
        return usesProxy() ? !proxySecret.isBlank() : !apiKey.isBlank();
    }

    boolean usesProxy() {
        return !proxyUrl.isBlank();
    }

    // 중계 서버: {proxyUrl}?model={model}, 아니면 Google generateContent 주소
    URI endpoint(String model) {
        if (usesProxy()) {
            String separator = proxyUrl.contains("?") ? "&" : "?";
            return URI.create(proxyUrl + separator + "model="
                    + java.net.URLEncoder.encode(model, java.nio.charset.StandardCharsets.UTF_8));
        }
        return URI.create("https://generativelanguage.googleapis.com/v1beta/models/"
                + model + ":generateContent");
    }

    /**
     * 요청 본문(contents, generationConfig 등)을 보내고 첫 후보의 텍스트를 돌려준다.
     * 모든 모델이 실패하면 503, API 키 오류나 대체 모델로 넘어가지 않는 실패(401·403 등)는 502.
     */
    public String generateText(Map<String, Object> body) {
        if (!configured()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, usesProxy()
                    ? "GEMINI_PROXY_SECRET가 필요합니다." : "GEMINI_API_KEY가 필요합니다.");
        }
        List<String> failures = new ArrayList<>(); // 응답용: 모델:상태
        List<String> details = new ArrayList<>();  // 로그용: 거부 사유까지
        for (String model : models) {
            try {
                RestClient.RequestBodySpec request = client.post().uri(endpoint(model));
                if (usesProxy()) request.header("x-buxby-proxy-secret", proxySecret);
                else request.header("x-goog-api-key", apiKey);
                String raw = request.body(body).retrieve().body(String.class);
                JsonNode root = mapper.readTree(raw);
                String text = root.path("candidates").path(0).path("content")
                        .path("parts").path(0).path("text").asText("");
                if (text.isBlank()) {
                    failures.add(model + ":EMPTY");
                    details.add(model + ":EMPTY");
                    continue;
                }
                if (!details.isEmpty()) log.warn("Gemini 대체 모델 사용: {} (실패: {})", model, details);
                return text;
            } catch (RestClientResponseException e) {
                int status = e.getStatusCode().value();
                // 응답 본문 전체는 남기지 않고 Google이 알려 준 거부 사유만 남긴다
                ErrorReason reason = errorReason(e.getResponseBodyAsString());
                failures.add(model + ":" + status);
                details.add(model + ":" + status + reason.label());
                if (!TRY_NEXT_MODEL.contains(status) || reason.keyError()) {
                    log.warn("Gemini 요청 실패: {}", details);
                    throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                            "Gemini API 요청에 실패했습니다 (HTTP " + status + ").", e);
                }
            } catch (ResourceAccessException e) {
                failures.add(model + ":TIMEOUT");
                details.add(model + ":TIMEOUT");
            } catch (Exception e) {
                failures.add(model + ":" + e.getClass().getSimpleName());
                details.add(model + ":" + e.getClass().getSimpleName());
            }
        }
        log.warn("Gemini 모든 모델 실패: {}", details);
        // 400은 키 오류 말고는 대체 모델로 넘어가므로, 모두 실패하면 '혼잡'과 같은 안내를 한다
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "AI 서버가 혼잡합니다. 잠시 후 다시 시도하세요. " + failures);
    }

    /** Gemini 오류 응답에서 꺼낸 거부 사유 (status·reason·짧은 message). 사용자 입력은 담지 않는다 */
    record ErrorReason(String status, String reason, String message) {
        boolean keyError() {
            return reason != null && KEY_ERRORS.contains(reason);
        }

        String label() {
            StringBuilder b = new StringBuilder();
            if (status != null) b.append("/").append(status);
            if (reason != null) b.append("/").append(reason);
            if (message != null) b.append(" (").append(message).append(")");
            return b.toString();
        }
    }

    // {"error":{"code":400,"message":"...","status":"INVALID_ARGUMENT","details":[{"reason":"API_KEY_INVALID"}]}}
    static ErrorReason errorReason(String body) {
        try {
            JsonNode error = new ObjectMapper().readTree(body == null ? "" : body).path("error");
            String status = error.path("status").asText(null);
            String reason = null;
            for (JsonNode detail : error.path("details")) {
                if (detail.hasNonNull("reason")) {
                    reason = detail.path("reason").asText();
                    break;
                }
            }
            String message = error.path("message").asText(null);
            if (message != null) {
                message = message.replaceAll("\\s+", " ").trim();
                if (message.length() > 160) message = message.substring(0, 160) + "…";
                if (message.isEmpty()) message = null;
            }
            return new ErrorReason(status, reason, message);
        } catch (Exception e) {
            return new ErrorReason(null, null, null);
        }
    }
}
