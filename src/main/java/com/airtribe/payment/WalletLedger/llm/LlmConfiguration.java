package com.airtribe.payment.WalletLedger.llm;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

@Configuration
public class LlmConfiguration {
    @Bean
    @ConditionalOnMissingBean(LlmClient.class)
    public LlmClient llmClient(
            ObjectProvider<RestClient.Builder> restClientBuilderProvider,
            ObjectMapper objectMapper,
            @Value("${llm.base-url:https://api.openai.com/v1}") String baseUrl,
            @Value("${llm.api-key:}") String apiKey,
            @Value("${llm.model:gpt-4o-mini}") String model) {
        if (!StringUtils.hasText(apiKey)) {
            return new UnavailableLlmClient();
        }
        return new OpenAiCompatibleLlmClient(
                restClientBuilderProvider.getObject(), objectMapper, baseUrl, apiKey, model);
    }
}
