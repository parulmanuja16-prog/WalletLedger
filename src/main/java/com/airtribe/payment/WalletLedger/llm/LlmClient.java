package com.airtribe.payment.WalletLedger.llm;

public interface LlmClient {
    String completeJson(String systemPrompt, String userPrompt);
}
