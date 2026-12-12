package com.airtribe.payment.WalletLedger.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "app.worker.enabled", havingValue = "true")
public class ReconciliationScheduler {
    private static final Logger logger = LoggerFactory.getLogger(ReconciliationScheduler.class);
    private final ReconciliationService reconciliationService;

    public ReconciliationScheduler(ReconciliationService reconciliationService) {
        this.reconciliationService = reconciliationService;
    }

    @Scheduled(cron = "${reconciliation.cron:0 0 * * * *}")
    public void runScheduledReconciliation() {
        try {
            reconciliationService.runNow();
        } catch (ReconciliationAlreadyRunningException exception) {
            logger.info("Skipping scheduled reconciliation because another run is active");
        }
    }
}
