package com.airtribe.payment.WalletLedger.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "app.worker.enabled", havingValue = "true")
public class RiskFlagExplanationScheduler {
    private static final Logger logger = LoggerFactory.getLogger(RiskFlagExplanationScheduler.class);
    private final RiskFlagExplanationService explanationService;

    public RiskFlagExplanationScheduler(RiskFlagExplanationService explanationService) {
        this.explanationService = explanationService;
    }

    @Scheduled(cron = "${risk.explanation.cron:0 0 2 * * *}")
    public void explainPreviousDaysFlags() {
        int explained = explanationService.explainPendingFlags();
        logger.info("Generated explanations for {} risk flags", explained);
    }
}
