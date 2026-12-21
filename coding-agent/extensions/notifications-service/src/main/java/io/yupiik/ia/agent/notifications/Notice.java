/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.notifications;

import io.yupiik.fusion.framework.build.api.json.JsonModel;
import java.time.Clock;
import java.util.regex.Pattern;

/** Versioned, deliberately minimal local reminder. Never contains tool arguments or assistant reply excerpts. */
@JsonModel
public record Notice(
        int version, String session, String title, String type, String source, long timestamp, String origin) {
    private static final Pattern CONTROLS = Pattern.compile("[\\p{Cntrl}\\s]+");

    public Notice {
        if (version != 1
                || session == null
                || session.isBlank()
                || session.length() > 256
                || title == null
                || title.length() > 256
                || Type.fromWire(type) == null
                || Source.fromWire(source) == null
                || timestamp < 0
                || (origin != null && Origin.fromWire(origin) == null)) {
            throw new IllegalArgumentException("Invalid notification envelope.");
        }
    }

    public Type noticeType() {
        return Type.fromWire(type);
    }

    public Source noticeSource() {
        return Source.fromWire(source);
    }

    /** Returns null when no origin was provided. */
    public Origin noticeOrigin() {
        return Origin.fromWire(origin);
    }

    public static Notice fromConfiguration(
            final NoticeConfiguration configuration, final Clock clock, final String origin) {
        return new Notice(
                1,
                label(configuration.session()),
                label(configuration.title()),
                configuration.type(),
                configuration.source(),
                configuration.timestamp() == null ? clock.millis() : configuration.timestamp(),
                origin);
    }

    private static String label(final String text) {
        final var clean =
                CONTROLS.matcher(text == null ? "" : text).replaceAll(" ").strip();
        final var end = Math.min(256, clean.length());
        return clean.substring(0, end > 0 && Character.isHighSurrogate(clean.charAt(end - 1)) ? end - 1 : end);
    }

    public enum Type {
        TURN_END,
        INPUT_REQUIRED,
        APPROVAL_REQUIRED,
        SESSION_ACKNOWLEDGED;

        private static Type fromWire(final String value) {
            return switch (value) {
                case "turn_end" -> TURN_END;
                case "input_required" -> INPUT_REQUIRED;
                case "approval_required" -> APPROVAL_REQUIRED;
                case "session_acknowledged" -> SESSION_ACKNOWLEDGED;
                case null, default -> null;
            };
        }
    }

    public enum Source {
        MAIN,
        BTW;

        private static Source fromWire(final String value) {
            return switch (value) {
                case "main" -> MAIN;
                case "btw" -> BTW;
                case null, default -> null;
            };
        }
    }

    public enum Origin {
        PERMISSION,
        SANDBOX;

        private static Origin fromWire(final String value) {
            return switch (value) {
                case "PERMISSION" -> PERMISSION;
                case "SANDBOX" -> SANDBOX;
                case null, default -> null;
            };
        }
    }
}
