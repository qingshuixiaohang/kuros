package com.kuros.kurosbackend.interaction.event;

public enum InteractionWindowMode {
    LEGACY, WINDOW, DRAIN;

    public static InteractionWindowMode parse(String value) {
        try { return valueOf(value.trim().toUpperCase(java.util.Locale.ROOT)); }
        catch (IllegalArgumentException invalid) { throw new IllegalStateException("Invalid app.interaction.window.mode='" + value + "'; expected legacy, window, or drain", invalid); }
    }
}
