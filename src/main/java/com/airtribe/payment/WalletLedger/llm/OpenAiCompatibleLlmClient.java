package com.airtribe.payment.WalletLedger.llm;

import org.springframework.web.client.RestClient;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

public class OpenAiCompatibleLlmClient implements LlmClient {
    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final String apiKey;
    private final String model;

    public OpenAiCompatibleLlmClient(
            RestClient.Builder restClientBuilder,
            ObjectMapper objectMapper,
            String baseUrl,
            String apiKey,
            String model) {
        this.restClient = restClientBuilder.baseUrl(baseUrl).build();
        this.objectMapper = objectMapper;
        this.apiKey = apiKey;
        this.model = model;
    }

    @Override
    public String completeJson(String systemPrompt, String userPrompt) {
        Map<String, Object> request = Map.of(
                "model", model,
                "messages", List.of(
                        Map.of("role", "system", "content", systemPrompt),
                        Map.of("role", "user", "content", userPrompt)),
                "response_format", Map.of("type", "json_object"));

        String responseBody = restClient.post()
                .uri("/chat/completions")
                .header("Authorization", "Bearer " + apiKey)
                .body(request)
                .retrieve()
                .body(String.class);
        if (responseBody == null) {
            throw new IllegalStateException("LLM provider returned an empty response");
        }

        try {
            JsonNode response = objectMapper.readTree(responseBody);
            JsonNode choices = response.get("choices");
            if (choices == null || !choices.isArray() || choices.isEmpty()) {
                throw new IllegalStateException("LLM provider response has no choices");
            }
            JsonNode choice = choices.get(0);
            JsonNode message = choice == null ? null : choice.get("message");
            JsonNode content = message == null ? null : message.get("content");
            if (content == null || content.stringValue() == null) {
                throw new IllegalStateException("LLM provider response has no JSON content");
            }
            return content.stringValue();
        } catch (JacksonException exception) {
            throw new IllegalStateException("LLM provider returned invalid JSON", exception);
        }
    }
}
