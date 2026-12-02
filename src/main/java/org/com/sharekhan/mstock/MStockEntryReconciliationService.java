package org.com.sharekhan.mstock;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.com.sharekhan.service.TradeExecutionService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** Recover crashes between a durable broker submission and its managed trade row. No order placement. */
@Service @RequiredArgsConstructor @Slf4j
public class MStockEntryReconciliationService {
    private final MStockSubmissionStore submissions;
    private final TradeExecutionService trades;
    @Scheduled(initialDelayString="${app.mstock.entry-reconciliation.initial-delay-ms:45000}",fixedDelayString="${app.mstock.entry-reconciliation.delay-ms:15000}")
    public void reconcile() {
        for(var entry:submissions.orphanEntries()) {
            try {if(trades.recoverMStockSubmittedEntry(entry.requestId(),entry.credentialId(),entry.tag()))
                log.info("MSTOCK_SUBMISSION_RECOVERED | credential={} | request={}",entry.credentialId(),entry.requestId());}
            catch(RuntimeException unavailable){log.warn("MSTOCK_SUBMISSION_RECOVERY_PENDING | credential={} | request={}",entry.credentialId(),entry.requestId());}
        }
    }
}
