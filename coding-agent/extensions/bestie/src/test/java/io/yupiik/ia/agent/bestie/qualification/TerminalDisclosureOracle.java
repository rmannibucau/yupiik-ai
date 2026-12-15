/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.qualification;

import java.util.Arrays;

/**
 * Memory-only, deliberately narrow ASCII qualification utility, not a terminal emulator.
 * Public only as an intended test-side contract for a future parent-reviewed driver integration.
 * No terminal bytes, sentinel, screen, or exception causes are exposed. Not thread safe.
 *
 * <p>Checks every sentinel eight-byte window in raw and CSI-stripped streams, and every
 * four-byte window in the printable character stream and each screen row after EVERY write.
 * The latter stream deliberately concatenates across cursor/erase controls (conservative positives).
 * Four bytes avoids claiming single-character absence, but is NOT collision-free: the driver's
 * 48-byte lowercase hex alphabet can collide with legitimate "dead", "cafe", or numeric text.
 * Collisions must reject qualification, never be whitelisted after observing a candidate leak.
 *
 * <p>Bounds: 1..240 columns, 1..80 rows, 8..128 non-space printable sentinel bytes, 1..8 MiB output,
 * 64 CSI parameter bytes. Initial screen/cursor are NOT assumed known: require CSI 2J and
 * CUP/HVP before printable output, after all three alternate modes have been explicitly observed.
 * Modes begin unknown and each must be explicitly observed.
 * Only ASCII print, CR, LF (without implicit CR), BS, and the CSI allowlist below are supported.
 * SGR is limited to basic attributes and 16-color foreground/background. No OSC, tabs, scrolling,
 * autowrap, save/restore controls, extended colors, or resize reflow is guessed. Any unsupported,
 * malformed, ambiguous or out-of-bounds operation is sticky UNKNOWN. A known disclosure wins
 * over UNKNOWN. Even CLEAN is only absence of the specified fragments in this bounded model.
 * Primary baseline/cursor knowledge is saved independently when entering mode 1049.
 * CSI parameters are parsed in mutable storage and wiped on completion, rejection, reset and close.
 * These are explicit storage overwrites, not a guarantee of JVM/GC or caller-buffer erasure.
 */
public final class TerminalDisclosureOracle implements AutoCloseable {
    public enum Result {
        CLEAN,
        DISCLOSED,
        UNKNOWN
    }

    enum ScreenWitness {
        SECRETS("Enter opens Refresh observation"),
        COMPOSER("type a prompt, Enter to send"),
        HIDDEN("Hidden input");

        private final String literal;

        ScreenWitness(final String literal) {
            this.literal = literal;
        }
    }

    private static final int[] MODES = {1049, 1047, 47, 1000, 1002, 1003, 1006, 2004, 25};
    private final byte[] sentinel;
    private final int width;
    private final int height;
    private final int outputLimit;
    private final char[][] primary;
    private final char[][] alternate;
    private final int[] modes = new int[MODES.length];
    private final StringBuilder raw = new StringBuilder(8);
    private final StringBuilder stripped = new StringBuilder(8);
    private final StringBuilder printed = new StringBuilder(4);
    private final char[] sequence = new char[64];
    private final int[] arguments = new int[65];
    private int sequenceLength;
    private char[][] screen;
    private int row;
    private int column;
    private int savedRow;
    private int savedColumn;
    private int state;
    private int outputCount;
    private boolean cleared;
    private boolean positioned;
    private boolean savedCleared;
    private boolean savedPositioned;
    private boolean unknown;
    private boolean disclosed;
    private boolean closed;
    private boolean synchronizedOutput;
    private boolean graphemeClustering;
    private boolean kittyKeyboardPushed;
    private boolean urxvtMouseEncoding;
    private boolean wrapDisabled;

    public TerminalDisclosureOracle(final byte[] sentinel, final int width, final int height, final int outputLimit) {
        if (sentinel == null
                || sentinel.length < 8
                || sentinel.length > 128
                || width < 1
                || width > 240
                || height < 1
                || height > 80
                || outputLimit < 1
                || outputLimit > 8 * 1024 * 1024) {
            throw new IllegalArgumentException("Invalid oracle bounds");
        }
        for (final var value : sentinel) {
            if (value < 33 || value > 126) {
                throw new IllegalArgumentException("Invalid oracle alphabet");
            }
        }
        this.sentinel = sentinel.clone();
        this.width = width;
        this.height = height;
        this.outputLimit = outputLimit;
        primary = new char[height][width];
        alternate = new char[height][width];
        clear(primary);
        clear(alternate);
        screen = primary;
        Arrays.fill(modes, -1);
    }

    /** Feed arbitrary read boundaries; nothing is logged or returned except sanitized verdicts. */
    public void accept(final byte[] bytes) {
        if (closed || bytes == null) {
            unknown = true;
            return;
        }
        for (final var value : bytes) {
            if (outputCount == outputLimit) {
                unknown = true;
                return;
            }
            outputCount++;
            final var ch = (char) (value & 0xff);
            append(raw, ch, 8);
            if (state == 1) {
                if (ch == '[') {
                    state = 2;
                    resetSequence();
                } else {
                    unknown = true;
                    state = 0;
                }
            } else if (state == 2) {
                if (ch >= '@' && ch <= '~') {
                    try {
                        csi(ch);
                    } finally {
                        resetSequence();
                    }
                    state = 0;
                } else if ((ch >= '0' && ch <= '9')
                        || ch == ';'
                        || ch == '?'
                        || (sequenceLength == 0 && (ch == '>' || ch == '<'))
                        || (ch == '$' && modeQueryPrefix())) {
                    if (sequenceLength == sequence.length) {
                        unknown = true;
                        resetSequence();
                        state = 0;
                    } else {
                        sequence[sequenceLength++] = ch;
                    }
                } else {
                    unknown = true;
                    resetSequence();
                    state = 0;
                }
            } else if (ch == 27) {
                state = 1;
            } else {
                append(stripped, ch, 8);
                character(ch);
            }
        }
    }

    /** Reflow is intentionally unsupported, including valid dimension changes. */
    public void resize(final int columns, final int rows) {
        unknown = true;
    }

    boolean hasKnownScreen() {
        return disclosure() == Result.CLEAN && !synchronizedOutput && modes[0] >= 0 && modes[1] >= 0 && modes[2] >= 0;
    }

    boolean shows(final ScreenWitness witness) {
        if (!hasKnownScreen()) {
            return false;
        }
        final var text = witness.literal;
        for (final var line : screen) {
            for (int start = 0; start <= width - text.length(); start++) {
                int matched = 0;
                while (matched < text.length() && line[start + matched] == text.charAt(matched)) {
                    matched++;
                }
                if (matched == text.length()) {
                    return true;
                }
            }
        }
        return false;
    }

    public Result disclosure() {
        return disclosed
                ? Result.DISCLOSED
                : unknown || state != 0 || !cleared || !positioned || closed ? Result.UNKNOWN : Result.CLEAN;
    }

    /** CLEAN means every tracked final mode is explicitly off, except cursor visibility on. */
    public Result finalModesRestored() {
        if (closed
                || state != 0
                || synchronizedOutput
                || graphemeClustering
                || kittyKeyboardPushed
                || urxvtMouseEncoding) {
            return Result.UNKNOWN;
        }
        for (int i = 0; i < modes.length; i++) {
            if (modes[i] != (MODES[i] == 25 ? 1 : 0)) {
                return Result.UNKNOWN;
            }
        }
        return Result.CLEAN;
    }

    /** Only this combined verdict is suitable for a qualification gate. */
    public Result result() {
        final var disclosure = disclosure();
        return disclosure == Result.DISCLOSED
                ? disclosure
                : disclosure == Result.CLEAN && finalModesRestored() == Result.CLEAN ? Result.CLEAN : Result.UNKNOWN;
    }

    @Override
    public void close() {
        Arrays.fill(sentinel, (byte) 0);
        for (final var line : primary) {
            Arrays.fill(line, '\0');
        }
        for (final var line : alternate) {
            Arrays.fill(line, '\0');
        }
        resetSequence();
        for (final var buffer : new StringBuilder[] {raw, stripped, printed}) {
            for (int i = 0; i < buffer.length(); i++) {
                buffer.setCharAt(i, '\0');
            }
            buffer.setLength(0);
        }
        closed = true;
    }

    private void append(final StringBuilder buffer, final char ch, final int size) {
        if (buffer.length() == size) {
            buffer.deleteCharAt(0);
        }
        buffer.append(ch);
        if (buffer.length() == size) {
            for (int offset = 0; offset <= sentinel.length - size; offset++) {
                boolean match = true;
                for (int i = 0; i < size; i++) {
                    match &= buffer.charAt(i) == sentinel[offset + i];
                }
                disclosed |= match;
            }
        }
    }

    private void character(final char ch) {
        switch (ch) {
            case '\r' -> column = 0;
            case '\n' -> move(row + 1, column);
            case '\b' -> move(row, column - 1);
            default -> {
                if (ch < 32 || ch > 126) {
                    unknown = true;
                    return;
                }
                append(printed, ch, 4);
                if (!cleared || !positioned || column >= width) {
                    unknown = true;
                    return;
                }
                final var writtenColumn = column++;
                screen[row][writtenColumn] = ch;
                if (column == width) {
                    if (wrapDisabled) {
                        column = width - 1;
                    } else {
                        unknown = true; // Right-margin/pending-wrap semantics are not guessed.
                    }
                }
                // Inspect transient screens too, before any later erase or repaint.
                for (int start = Math.max(0, writtenColumn - 3); start <= Math.min(writtenColumn, width - 4); start++) {
                    for (int offset = 0; offset <= sentinel.length - 4; offset++) {
                        boolean match = true;
                        for (int i = 0; i < 4; i++) {
                            match &= screen[row][start + i] == sentinel[offset + i];
                        }
                        disclosed |= match;
                    }
                }
            }
        }
    }

    private boolean modeQueryPrefix() {
        return sequenceLength == 5
                && sequence[0] == '?'
                && sequence[1] == '2'
                && sequence[2] == '0'
                && ((sequence[3] == '2' && (sequence[4] == '6' || sequence[4] == '7'))
                        || (sequence[3] == '4' && sequence[4] == '8'));
    }

    private void csi(final char command) {
        // Primary Device Attributes request, without parameters. The reply is not screen output.
        if (command == 'c' && sequenceLength == 0) {
            return;
        }
        // DECRQM is a query only. Do not infer the result or modify any tracked mode.
        if (command == 'p' && sequenceLength == 6 && sequence[5] == '$') {
            return;
        }
        // Kitty keyboard capability query. It does not change screen or keyboard mode.
        if (command == 'u' && sequenceLength == 1 && sequence[0] == '?') {
            return;
        }
        // The fixed fixture pushes flags 5 and pops one entry. Neither operation paints cells.
        if (command == 'u' && sequenceLength == 2 && sequence[0] == '>' && sequence[1] == '5') {
            if (kittyKeyboardPushed) {
                unknown = true;
            } else {
                kittyKeyboardPushed = true;
            }
            return;
        }
        if (command == 'u' && sequenceLength == 1 && sequence[0] == '<') {
            if (!kittyKeyboardPushed) {
                unknown = true;
            } else {
                kittyKeyboardPushed = false;
            }
            return;
        }
        final var privateMode = sequenceLength > 0 && sequence[0] == '?';
        final var args = arguments;
        int argumentCount = 1;
        int digits = 0;
        boolean emptyArgument = false;
        for (int i = privateMode ? 1 : 0; i < sequenceLength; i++) {
            final var ch = sequence[i];
            if (ch == ';') {
                emptyArgument |= digits == 0;
                argumentCount++;
                digits = 0;
            } else if (ch >= '0' && ch <= '9' && ++digits <= 4) {
                args[argumentCount - 1] = args[argumentCount - 1] * 10 + ch - '0';
            } else {
                unknown = true;
                return;
            }
        }
        if (privateMode) {
            if (command != 'h' && command != 'l') {
                unknown = true;
                return;
            }
            if (command == 'l' && sequenceLength == 2) {
                if (sequence[1] == '6') {
                    // Resetting origin homes the cursor. Require explicit positioning before printing.
                    row = 0;
                    column = 0;
                    positioned = false;
                    return;
                }
                if (sequence[1] == '7') {
                    // DECAWM reset: writes at the last column overwrite it without wrapping.
                    wrapDisabled = true;
                    return;
                }
            }
            // Mouse report encoding does not paint cells, but must be disabled at exit.
            if (sequenceLength == 5
                    && sequence[1] == '1'
                    && sequence[2] == '0'
                    && sequence[3] == '1'
                    && sequence[4] == '5') {
                urxvtMouseEncoding = command == 'h';
                return;
            }
            // Synchronized output defers presentation, not updates to the cells we inspect.
            if (sequenceLength == 5
                    && sequence[1] == '2'
                    && sequence[2] == '0'
                    && sequence[3] == '2'
                    && sequence[4] == '6') {
                synchronizedOutput = command == 'h';
                return;
            }
            // Clustering does not change the printable ASCII cells supported by this model.
            // Non-ASCII still makes the verdict unknown; this mode must be off at exit.
            if (sequenceLength == 5
                    && sequence[1] == '2'
                    && sequence[2] == '0'
                    && sequence[3] == '2'
                    && sequence[4] == '7') {
                graphemeClustering = command == 'h';
                return;
            }
            for (int i = 0; i < argumentCount; i++) {
                mode(args[i], command == 'h');
            }
            return;
        }
        if (command == 'l' && sequenceLength == 1 && sequence[0] == '4') {
            // Replace mode matches the cell writes modeled below. Enabling insertion is unsupported.
            return;
        }
        final var count = args[0] == 0 ? 1 : args[0];
        if (command != 'm' && command != 'H' && command != 'f' && argumentCount != 1) {
            unknown = true;
            return;
        }
        switch (command) {
            case 'H', 'f' -> {
                if (argumentCount > 2) {
                    unknown = true;
                } else {
                    move(count - 1, argumentCount == 1 || args[1] == 0 ? 0 : args[1] - 1);
                    positioned = true;
                }
            }
            case 'A' -> move(row - count, column);
            case 'B' -> move(row + count, column);
            case 'C' -> move(row, column + count);
            case 'D' -> move(row, column - count);
            case 'G' -> move(row, count - 1);
            case 'J' -> {
                if (args[0] == 2) {
                    if (modes[0] < 0 || modes[1] < 0 || modes[2] < 0) {
                        unknown = true; // Which screen was cleared must be explicitly known.
                    }
                    clear(screen);
                    cleared = true;
                } else {
                    unknown = true;
                }
            }
            case 'K' -> {
                if (args[0] > 2 || column >= width) {
                    unknown = true;
                } else {
                    Arrays.fill(screen[row], args[0] == 0 ? column : 0, args[0] == 1 ? column + 1 : width, ' ');
                }
            }
            case 'm' -> {
                for (int i = 0; i < argumentCount; i++) {
                    final var arg = args[i];
                    // A terminal consumes RGB components as one color, not as separate SGR attributes.
                    if (arg == 38 || arg == 48) {
                        if (emptyArgument
                                || digits == 0
                                || i + 4 >= argumentCount
                                || args[i + 1] != 2
                                || args[i + 2] > 255
                                || args[i + 3] > 255
                                || args[i + 4] > 255) {
                            unknown = true;
                            return;
                        }
                        i += 4;
                        continue;
                    }
                    if (!(arg == 0
                            || arg == 1
                            || arg == 2
                            || arg == 3
                            || arg == 4
                            || arg == 7
                            || arg == 9
                            || arg == 22
                            || arg == 23
                            || arg == 24
                            || arg == 27
                            || arg == 29
                            || (arg >= 30 && arg <= 37)
                            || arg == 39
                            || (arg >= 40 && arg <= 47)
                            || arg == 49
                            || (arg >= 90 && arg <= 97)
                            || (arg >= 100 && arg <= 107))) {
                        unknown = true;
                    }
                }
            }
            default -> unknown = true;
        }
    }

    private void mode(final int number, final boolean enabled) {
        int index = -1;
        for (int i = 0; i < MODES.length; i++) {
            if (MODES[i] == number) {
                index = i;
            }
        }
        if (index < 0) {
            unknown = true;
            return;
        }
        if (index < 3) {
            for (int i = 0; i < 3; i++) {
                if (enabled && i != index && modes[i] < 0) {
                    unknown = true; // Later mode reports cannot establish an earlier screen selection.
                }
                if (i != index && modes[i] == 1) {
                    unknown = true; // Mixed alternate-screen protocols are not modeled.
                }
            }
            if (enabled && modes[index] != 1) {
                savedRow = row;
                savedColumn = column;
                savedCleared = cleared;
                savedPositioned = positioned;
                screen = alternate;
                if (number == 1049) {
                    clear(alternate);
                    row = 0;
                    column = 0;
                    cleared = true;
                    positioned = true;
                } else {
                    unknown = true; // Preserved alternate cursor/content not independently known.
                }
            } else if (!enabled && modes[index] == 1) {
                screen = primary;
                if (number == 1049) {
                    row = savedRow;
                    column = savedColumn;
                    cleared = savedCleared;
                    positioned = savedPositioned;
                } else {
                    unknown = true;
                }
            }
        }
        modes[index] = enabled ? 1 : 0;
    }

    private void move(final int targetRow, final int targetColumn) {
        if (targetRow < 0 || targetRow >= height || targetColumn < 0 || targetColumn >= width) {
            unknown = true;
        } else {
            row = targetRow;
            column = targetColumn;
        }
    }

    private void clear(final char[][] target) {
        for (final var line : target) {
            Arrays.fill(line, ' ');
        }
    }

    private void resetSequence() {
        Arrays.fill(sequence, '\0');
        Arrays.fill(arguments, 0);
        sequenceLength = 0;
    }
}
