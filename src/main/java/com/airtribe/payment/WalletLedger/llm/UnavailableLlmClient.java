package com.airtribe.payment.WalletLedger.llm;

public class UnavailableLlmClient implements LlmClient {
    @Override
    public String completeJson(String systemPrompt, String userPrompt) {
        throw new IllegalStateException(
                "No LLM provider is configured; set llm.api-key to enable LLM features");
    }
}
