package com.kuros.kurosbackend.interaction.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

@Component
public class InteractionInboxCleanup {
    private static final Logger log = LoggerFactory.getLogger(InteractionInboxCleanup.class);
    private final InteractionEventInbox inbox;
    private final int retentionDays;

    public InteractionInboxCleanup(InteractionEventInbox inbox,
            @Value("${app.interaction.window.retention-days:7}") int retentionDays) {
        this.inbox = inbox;
        this.retentionDays = retentionDays;
    }

    @Scheduled(cron = "${app.interaction.window.retention-cron:0 30 3 * * *}")
    public void deleteExpiredApplied() {
        if (retentionDays <= 0) return;
        int deleted = inbox.deleteAppliedBefore(LocalDateTime.now().minusDays(retentionDays));
        if (deleted > 0) log.info("清理互动收件箱 APPLIED 行：count={} retentionDays={}", deleted, retentionDays);
    }
}
