package com.kuros.kurosbackend.interaction.event;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class InteractionWindowSettingsValidator {
    public InteractionWindowSettingsValidator(@Value("${app.interaction.async.enabled:false}") boolean async,
            @Value("${app.interaction.window.mode:legacy}") String mode) {
        InteractionWindowMode parsed = InteractionWindowMode.parse(mode);
        if (!async && parsed != InteractionWindowMode.LEGACY)
            throw new IllegalStateException("app.interaction.async.enabled=false requires app.interaction.window.mode=legacy; valid modes: legacy, window, drain");
    }
}
