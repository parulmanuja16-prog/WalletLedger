package com.airtribe.payment.WalletLedger.llm;

public class FixedJsonLlmClient implements LlmClient {
    private final String response;
    private String lastSystemPrompt;
    private String lastUserPrompt;

    public FixedJsonLlmClient(String response) {
        this.response = response;
    }

    @Override
    public String completeJson(String systemPrompt, String userPrompt) {
        lastSystemPrompt = systemPrompt;
        lastUserPrompt = userPrompt;
        return response;
    }

    public String lastSystemPrompt() {
        return lastSystemPrompt;
    }

    public String lastUserPrompt() {
        return lastUserPrompt;
    }
}
