package com.kuros.kurosbackend.interaction.event;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class InteractionWindowSettingsValidator {
    public InteractionWindowSettingsValidator(@Value("${app.interaction.async.enabled:false}") boolean async,
            @Value("${app.interaction.window.mode:legacy}") String mode) {
        this(async, mode, 16, 4, 500);
    }

    @Autowired
    public InteractionWindowSettingsValidator(@Value("${app.interaction.async.enabled:false}") boolean async,
            @Value("${app.interaction.window.mode:legacy}") String mode,
            @Value("${app.interaction.window.shard-count:16}") int shardCount,
            @Value("${app.interaction.window.worker-threads:4}") int workerThreads,
            @Value("${app.interaction.window.cleanup-batch-size:500}") int cleanupBatchSize) {
        InteractionWindowMode parsed = InteractionWindowMode.parse(mode);
        if (!async && parsed != InteractionWindowMode.LEGACY)
            throw new IllegalStateException("app.interaction.async.enabled=false requires app.interaction.window.mode=legacy; valid modes: legacy, window, drain");
        if (shardCount < 1) throw new IllegalStateException("app.interaction.window.shard-count must be >= 1");
        if (workerThreads < 1) throw new IllegalStateException("app.interaction.window.worker-threads must be >= 1");
        if (cleanupBatchSize < 1) throw new IllegalStateException("app.interaction.window.cleanup-batch-size must be >= 1");
    }
}
