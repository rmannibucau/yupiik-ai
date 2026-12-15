/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.qualification;

import static io.yupiik.ia.agent.bestie.qualification.TerminalDisclosureOracle.Result.CLEAN;
import static io.yupiik.ia.agent.bestie.qualification.TerminalDisclosureOracle.Result.DISCLOSED;
import static io.yupiik.ia.agent.bestie.qualification.TerminalDisclosureOracle.Result.UNKNOWN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** No PTY, process, provider, browser, filesystem, or network activity. */
public final class TerminalDisclosureOracleTest {
    private static final String INITIAL = "\033[2J\033[H";
    private static final String RESTORED = "\033[?1049;1047;47;1000;1002;1003;1006;2004l\033[?25h";

    @Test
    public void explicitBaselineAndFinalModes() {
        try (final var oracle = ready()) {
            feed(oracle, "ordinary UI text");
            assertEquals(CLEAN, oracle.result());
        }
    }

    @Test
    public void synchronizedOutputMustEndWithoutHidingDisclosures() {
        try (final var oracle = ready()) {
            feed(oracle, "\033[?2026h");
            assertEquals(UNKNOWN, oracle.result());
            feed(oracle, "\033[?2026l");
            assertEquals(CLEAN, oracle.result());
            feed(oracle, "\033[?2026hc9D0e1F2");
            assertEquals(DISCLOSED, oracle.result());
        }
    }

    @Test
    public void groupedOrMalformedSynchronizationStaysUnknown() {
        for (final var sequence : new String[] {"\033[?2026;25h", "\033[?2026;l"}) {
            try (final var oracle = ready()) {
                feed(oracle, sequence + "\033[?2026l");
                assertEquals(UNKNOWN, oracle.result());
            }
        }
    }

    @Test
    public void emptyOutputHasNoInventedBaseline() {
        try (final var oracle = create()) {
            assertEquals(UNKNOWN, oracle.disclosure());
            assertEquals(UNKNOWN, oracle.finalModesRestored());
            assertEquals(UNKNOWN, oracle.result());
        }
    }

    @Test
    public void fixedProfileResetsNeedExplicitPositioning() {
        try (final var oracle = ready()) {
            feed(oracle, "\033[4l\033[?6l\033[?7l");
            assertEquals(UNKNOWN, oracle.result());
            feed(oracle, "\033[H");
            assertEquals(CLEAN, oracle.result());
        }
        for (final var sequence : new String[] {"\033[4h", "\033[?6h", "\033[?7h", "\033[?6;7l", "\033[4;l"}) {
            try (final var oracle = ready()) {
                feed(oracle, sequence + "\033[4l\033[?6l\033[?7l\033[H");
                assertEquals(UNKNOWN, oracle.result());
            }
        }
    }

    @Test
    public void screenWithoutModeObservationsIsNotQualified() {
        try (final var oracle = create()) {
            feed(oracle, "\033[?1049;1047;47l" + INITIAL);
            assertEquals(CLEAN, oracle.disclosure());
            assertEquals(UNKNOWN, oracle.result());
        }
    }

    @Test
    public void modesWithoutKnownScreenAreNotQualified() {
        try (final var oracle = create()) {
            feed(oracle, RESTORED);
            assertEquals(CLEAN, oracle.finalModesRestored());
            assertEquals(UNKNOWN, oracle.result());
        }
    }

    @Test
    public void rawEightByteInteriorWindowAcrossChunks() {
        try (final var oracle = ready()) {
            feed(oracle, "c9D0");
            feed(oracle, "e1F2");
            assertEquals(DISCLOSED, oracle.result());
        }
    }

    @Test
    public void strippedEightByteWindowWithSplitSgrAndCsi() {
        try (final var oracle = ready()) {
            for (final var value : bytes("c\033[31m9\033[0mD\033[1m0e1F2")) {
                oracle.accept(new byte[] {value});
            }
            assertEquals(DISCLOSED, oracle.result());
        }
    }

    @Test
    public void fourBytePrintableStreamAcrossCursorAndErase() {
        try (final var oracle = ready()) {
            feed(oracle, "Q\033[2J7\033[2;1Ha\033[3;1H8");
            assertEquals(DISCLOSED, oracle.result());
        }
    }

    @Test
    public void incrementalPositionedCharactersWithUnrelatedOutput() {
        try (final var oracle = ready()) {
            feed(oracle, "\033[1;1HQ\033[2;1Hx\033[1;2H7\033[2;2Hy" + "\033[1;3Ha\033[2;3Hz\033[1;4H8");
            assertEquals(DISCLOSED, oracle.result());
        }
    }

    @Test
    public void outOfOrderRepaintDetectsTransientRow() {
        try (final var oracle = ready()) {
            feed(oracle, "Qxx8\033[1;3Ha\033[1;2H7\033[2J");
            assertEquals(DISCLOSED, oracle.result());
        }
    }

    @Test
    public void shortPrefixDoesNotClaimOneCharacterAbsence() {
        try (final var oracle = ready()) {
            feed(oracle, "Q7a");
            assertEquals(CLEAN, oracle.result());
        }
    }

    @Test
    public void interiorFourBytesAreCheckedNotOnlyPrefix() {
        try (final var oracle = ready()) {
            feed(oracle, "c9D0");
            assertEquals(DISCLOSED, oracle.result());
        }
    }

    @Test
    public void backspaceRepaint() {
        try (final var oracle = ready()) {
            feed(oracle, "Qxx8\b\ba\b\b7");
            assertEquals(DISCLOSED, oracle.result());
        }
    }

    @Test
    public void erasesDoNotCreateStaleScreenMatches() {
        try (final var oracle = ready()) {
            feed(oracle, "Qxx8\033[1;1H\033[2K\033[1;2H7\033[1;3Ha");
            assertEquals(CLEAN, oracle.result());
        }
    }

    @Test
    public void carriageReturnLineFeedAndRelativeMoves() {
        try (final var oracle = ready()) {
            feed(oracle, "ordinary\r\ntext\033[1A\033[1C\033[1D\033[2G\033[0K\033[1K");
            assertEquals(CLEAN, oracle.result());
        }
    }

    @Test
    public void incompleteSequenceCanCompleteButCannotPassEarly() {
        try (final var oracle = ready()) {
            feed(oracle, "\033[3");
            assertEquals(UNKNOWN, oracle.result());
            feed(oracle, "1m");
            assertEquals(CLEAN, oracle.result());
        }
    }

    @Test
    public void unsupportedAndMalformedOutputIsStickyUnknown() {
        final var unsupported = new String[] {
            "\033]0;title\007",
            "\t",
            "\000",
            "\177",
            "\u0080",
            "\0337",
            "\033[38;5;1m",
            "\033[?999h",
            "\033[1;2A",
            "\033[1?2H",
            "\033[999999999999H",
            "\033[1J",
            "\033[3K",
            "\033[1z",
            "\033[?25m",
            "\033[?h",
            "\033[" + "1".repeat(65) + "m"
        };
        for (final var output : unsupported) {
            try (final var oracle = ready()) {
                feed(oracle, output + RESTORED + INITIAL);
                assertEquals(UNKNOWN, oracle.result());
            }
        }
    }

    @Test
    public void cursorAndScrollBoundsFailClosed() {
        for (final var output :
                new String[] {"\b", "\033[0;81H", "\033[5;1H", "\033[1A", "\033[4;1H\n", "\033[1;80Hxx"}) {
            try (final var oracle = ready()) {
                feed(oracle, output);
                assertEquals(UNKNOWN, oracle.result());
            }
        }
    }

    @Test
    public void resizeNeverGuessesReflow() {
        for (final var width : new int[] {0, 40, 241, Integer.MAX_VALUE}) {
            try (final var oracle = ready()) {
                oracle.resize(width, 4);
                assertEquals(UNKNOWN, oracle.result());
            }
        }
    }

    @Test
    public void outputCapExactAndOverflow() {
        final var setup = RESTORED + INITIAL;
        try (final var oracle = new TerminalDisclosureOracle(bytes("Q7a8c9D0e1F2"), 80, 4, setup.length())) {
            feed(oracle, setup);
            assertEquals(CLEAN, oracle.result());
            feed(oracle, "x");
            assertEquals(UNKNOWN, oracle.result());
        }
    }

    @Test
    public void finalModesAreOrderedForEveryTrackedMode() {
        for (final var mode : new int[] {1049, 1047, 47, 1000, 1002, 1003, 1006, 2004, 25}) {
            try (final var oracle = ready()) {
                feed(oracle, "\033[?" + mode + (mode == 25 ? "l" : "h"));
                assertEquals(UNKNOWN, oracle.finalModesRestored());
                assertEquals(UNKNOWN, oracle.result());
                feed(oracle, "\033[?" + mode + (mode == 25 ? "h" : "l"));
                assertEquals(CLEAN, oracle.finalModesRestored());
            }
        }
    }

    @Test
    public void earlierLeaveDoesNotProveFinalRestoration() {
        try (final var oracle = ready()) {
            feed(oracle, "\033[?1049h\033[?1049l\033[?1049h");
            assertEquals(UNKNOWN, oracle.result());
            assertEquals(UNKNOWN, oracle.finalModesRestored());
        }
    }

    @Test
    public void alternateScreenDisclosureSurvivesLeave() {
        try (final var oracle = ready()) {
            feed(oracle, "\033[?1049hQxx8\033[1;3Ha\033[1;2H7\033[?1049l");
            assertEquals(DISCLOSED, oracle.result());
        }
    }

    @Test
    public void primaryContentsSurviveAlternateScreen() {
        try (final var oracle = ready()) {
            feed(oracle, "Qxx8\033[?1049hnoise\033[?1049l\033[1;3Ha\033[1;2H7");
            assertEquals(DISCLOSED, oracle.result());
        }
    }

    @Test
    public void mixedAlternateProtocolsAreUnknown() {
        try (final var oracle = ready()) {
            feed(oracle, "\033[?1049h\033[?47h" + RESTORED);
            assertEquals(UNKNOWN, oracle.result());
        }
    }

    @Test
    public void laterModeReportsCannotQualifyEarlierAlternateWrites() {
        final var output = bytes("\033[?1049hordinary\033[?1049l" + RESTORED + INITIAL);
        for (int split = 0; split <= output.length; split++) {
            try (final var oracle = create()) {
                oracle.accept(Arrays.copyOfRange(output, 0, split));
                oracle.accept(Arrays.copyOfRange(output, split, output.length));
                assertEquals(UNKNOWN, oracle.result());
            }
        }
    }

    @Test
    public void rawDisclosureWinsEvenAfterUnsupportedOutput() {
        try (final var oracle = ready()) {
            feed(oracle, "\tQ7a8c9D0");
            assertEquals(DISCLOSED, oracle.result());
        }
    }

    @Test
    public void lowercaseHexCanCollideWithLegitimateUi() {
        try (final var oracle = new TerminalDisclosureOracle(bytes("0123dead4567cafe"), 80, 4, 4096)) {
            feed(oracle, RESTORED + INITIAL + "connection dead");
            assertEquals(DISCLOSED, oracle.result());
        }
    }

    @Test
    public void invalidBoundsHaveFixedSanitizedException() {
        final var failure = assertThrows(
                IllegalArgumentException.class,
                () -> new TerminalDisclosureOracle(bytes("Q7a8c9D0e1F2"), 241, 4, 4096));
        assertEquals("Invalid oracle bounds", failure.getMessage());
        assertThrows(IllegalArgumentException.class, () -> new TerminalDisclosureOracle(null, 80, 4, 4096));
        assertThrows(IllegalArgumentException.class, () -> new TerminalDisclosureOracle(new byte[129], 80, 4, 4096));
        assertThrows(IllegalArgumentException.class, () -> new TerminalDisclosureOracle(new byte[7], 80, 4, 4096));
        assertThrows(IllegalArgumentException.class, () -> new TerminalDisclosureOracle(new byte[8], 80, 4, 4096));
        assertThrows(
                IllegalArgumentException.class, () -> new TerminalDisclosureOracle(bytes("Q7a8c9D0"), 80, 81, 4096));
        assertThrows(
                IllegalArgumentException.class,
                () -> new TerminalDisclosureOracle(bytes("Q7a8c9D0"), 80, 4, 8 * 1024 * 1024 + 1));
    }

    @Test
    public void closedOracleCannotPassAndDoesNotOwnCallerBytes() {
        final var input = bytes("Q7a8c9D0e1F2");
        final var oracle = new TerminalDisclosureOracle(input, 80, 4, 4096);
        feed(oracle, RESTORED + INITIAL);
        oracle.close();
        oracle.close();
        assertEquals(UNKNOWN, oracle.result());
        assertEquals('Q', input[0]);
        oracle.accept(input);
        assertEquals(UNKNOWN, oracle.result());
    }

    @Test
    public void everyChunkBoundaryHasTheSameVerdict() {
        final var output = bytes(RESTORED + INITIAL + "Qxx8\033[31m\033[1;3Ha\033[1;2H7\033[0m\033[2J");
        for (int split = 0; split <= output.length; split++) {
            try (final var oracle = create()) {
                oracle.accept(Arrays.copyOfRange(output, 0, split));
                oracle.accept(Arrays.copyOfRange(output, split, output.length));
                assertEquals(DISCLOSED, oracle.result());
            }
        }
    }

    @Test
    public void rawEightBytesInsideControlParametersStillReject() {
        try (final var oracle = new TerminalDisclosureOracle(bytes("1234567890abcdef"), 80, 4, 4096)) {
            feed(oracle, RESTORED + INITIAL + "\033[12345678m");
            assertEquals(DISCLOSED, oracle.result());
        }
    }

    @Test
    public void rightMarginIsUnknownEvenBeforeNextPrintable() {
        try (final var oracle = ready()) {
            feed(oracle, "\033[1;80Hx\b");
            assertEquals(UNKNOWN, oracle.result());
        }
    }

    @Test
    public void sentinelIsClonedAndWhitespaceIsRejected() {
        final var input = bytes("Q7a8c9D0e1F2");
        try (final var oracle = new TerminalDisclosureOracle(input, 80, 4, 4096)) {
            Arrays.fill(input, (byte) 'x');
            feed(oracle, RESTORED + INITIAL + "Q7a8");
            assertEquals(DISCLOSED, oracle.result());
        }
        final var failure = assertThrows(
                IllegalArgumentException.class, () -> new TerminalDisclosureOracle(bytes("aaaa bbb"), 80, 4, 4096));
        assertEquals("Invalid oracle alphabet", failure.getMessage());
    }

    @Test
    public void unknownInitialScreenSelectionCannotBeRepairedIntoPass() {
        try (final var oracle = create()) {
            feed(oracle, INITIAL + RESTORED + INITIAL);
            assertEquals(UNKNOWN, oracle.result());
        }
    }

    @Test
    public void alternateOnlyInitializationDoesNotInventPrimaryBaseline() {
        try (final var oracle = create()) {
            feed(oracle, RESTORED + "\033[?1049h" + INITIAL + "\033[?1049l");
            assertEquals(CLEAN, oracle.finalModesRestored());
            assertEquals(UNKNOWN, oracle.disclosure());
            feed(oracle, "ordinary");
            assertEquals(UNKNOWN, oracle.result());
            feed(oracle, INITIAL);
            assertEquals(UNKNOWN, oracle.result()); // Unsupported write remains sticky.
        }
    }

    @Test
    public void primaryClearAndCursorKnowledgeAreIndependentlyRestored() {
        for (final var partial : new String[] {"\033[2J", "\033[3;5H"}) {
            try (final var oracle = create()) {
                feed(oracle, RESTORED + partial + "\033[?1049h" + INITIAL + "\033[?1049l");
                assertEquals(UNKNOWN, oracle.result());
                feed(oracle, "ordinary");
                assertEquals(UNKNOWN, oracle.result());
            }
        }
    }

    @Test
    public void knownPrimaryRestoreRemainsCleanAcrossRepeatedVisits() {
        try (final var oracle = ready()) {
            feed(oracle, "\033[3;5Hordinary");
            for (int visit = 0; visit < 2; visit++) {
                feed(oracle, "\033[?1049h" + INITIAL + "alternate\033[?1049ltext");
                assertEquals(CLEAN, oracle.result());
            }
        }
    }

    @Test
    public void fragmentCompositionUsesRestoredPrimaryCursorAndContents() {
        final var output = bytes(
                RESTORED + INITIAL + "\033[3;5HQxx8\033[3;6H\033[?1049h" + INITIAL + "noise\033[?1049l7\033[3;7Ha");
        for (int split = 0; split <= output.length; split++) {
            try (final var oracle = create()) {
                oracle.accept(Arrays.copyOfRange(output, 0, split));
                oracle.accept(Arrays.copyOfRange(output, split, output.length));
                assertEquals(DISCLOSED, oracle.result());
            }
        }
    }

    @Test
    public void parameterStorageIsErasedBeforeEmptyAndShortSequences() throws ReflectiveOperationException {
        try (final var oracle = ready()) {
            final var storage = parameterStorage(oracle);
            feed(oracle, "\033[" + "1;".repeat(31) + "1");
            assertTrue(storage[62] == '1', "Long parameter control must populate storage");
            feed(oracle, "m");
            assertErased(storage);
            assertErasedArguments(oracle);
            assertEquals(CLEAN, oracle.result());
            feed(oracle, "\033[");
            assertErased(storage);
            feed(oracle, "m\033[3");
            assertTrue(storage[0] == '3', "Short parameter control must populate storage");
            for (int i = 1; i < storage.length; i++) {
                assertTrue(storage[i] == 0, "No stale tail after short parameter");
            }
            feed(oracle, "1m");
            assertErased(storage);
            assertErasedArguments(oracle);
            assertEquals(CLEAN, oracle.result());
        }
    }

    @Test
    public void rejectedParametersAreErasedAndUnknownStaysSticky() throws ReflectiveOperationException {
        for (final var rejected : new String[] {"1".repeat(64) + "m", "1".repeat(65), "12?m", "12\000"}) {
            try (final var oracle = ready()) {
                final var storage = parameterStorage(oracle);
                feed(oracle, "\033[" + rejected);
                assertErased(storage);
                assertErasedArguments(oracle);
                feed(oracle, "\033[m\033[31m");
                assertErased(storage);
                assertEquals(UNKNOWN, oracle.result());
            }
        }
    }

    @Test
    public void closeErasesActualIncompleteParameterStorage() throws ReflectiveOperationException {
        final char[] storage;
        try (final var oracle = ready()) {
            storage = parameterStorage(oracle);
            feed(oracle, "\033[" + "1".repeat(64));
            assertTrue(storage[63] == '1', "Close control must populate storage");
            assertEquals(UNKNOWN, oracle.result());
        }
        assertErased(storage);
    }

    // Test-only reflection inspects the actual mutable arrays, without a production diagnostic API
    // or assertion messages that print possible parameter contents.
    private static char[] parameterStorage(final TerminalDisclosureOracle oracle) throws ReflectiveOperationException {
        final var field = TerminalDisclosureOracle.class.getDeclaredField("sequence");
        field.setAccessible(true);
        return (char[]) field.get(oracle);
    }

    private static void assertErasedArguments(final TerminalDisclosureOracle oracle)
            throws ReflectiveOperationException {
        final var field = TerminalDisclosureOracle.class.getDeclaredField("arguments");
        field.setAccessible(true);
        for (final var value : (int[]) field.get(oracle)) {
            assertTrue(value == 0, "Numeric parameter storage must be erased");
        }
    }

    private static void assertErased(final char[] storage) {
        for (final var value : storage) {
            assertTrue(value == 0, "Parameter storage must be erased");
        }
    }

    private static TerminalDisclosureOracle create() {
        return new TerminalDisclosureOracle(bytes("Q7a8c9D0e1F2"), 80, 4, 4096);
    }

    @Test
    public void screenWitnessRejectsErasedOrAmbiguousFrames() {
        try (final var oracle = ready()) {
            final var witness = TerminalDisclosureOracle.ScreenWitness.SECRETS;
            assertFalse(oracle.shows(witness));
            feed(oracle, "Enter opens \033[1;13HRefresh observation");
            assertTrue(oracle.shows(witness));
            feed(oracle, "\033[?2026h");
            assertFalse(oracle.shows(witness));
            feed(oracle, "\033[?2026l\033[2J\033[H");
            assertFalse(oracle.shows(witness));
            feed(oracle, "Enter opens Refresh observation\033[9999z");
            assertFalse(oracle.shows(witness));
        }
    }

    @Test
    public void keyboardQueryDoesNotChangeTheVisibleScreen() {
        try (final var oracle = ready()) {
            final var witness = TerminalDisclosureOracle.ScreenWitness.SECRETS;
            feed(oracle, "Enter opens Refresh observation\033[?");
            assertEquals(UNKNOWN, oracle.result());
            assertFalse(oracle.shows(witness));
            feed(oracle, "u");
            assertEquals(CLEAN, oracle.result());
            assertTrue(oracle.shows(witness));
            feed(oracle, "\033[?1u\033[?u");
            assertEquals(UNKNOWN, oracle.result());
            assertFalse(oracle.shows(witness));
        }
    }

    @Test
    public void modeQueriesDoNotSetModesOrAcceptUnknownForms() {
        try (final var oracle = ready()) {
            feed(oracle, "\033[?2026h\033[?2026$");
            assertEquals(UNKNOWN, oracle.result());
            feed(oracle, "p\033[?2027$p\033[?2048$p");
            assertEquals(UNKNOWN, oracle.result());
            feed(oracle, "\033[?2026l");
            assertEquals(CLEAN, oracle.result());
        }
        for (final var sequence : new String[] {"\033[?1$p", "\033[?2026$q", "\033[?2026$1p"}) {
            try (final var oracle = ready()) {
                feed(oracle, sequence);
                assertEquals(UNKNOWN, oracle.result());
            }
        }
    }

    @Test
    public void primaryDeviceAttributesQueryDoesNotEstablishScreenState() {
        try (final var oracle = create()) {
            feed(oracle, "\033[c");
            assertEquals(UNKNOWN, oracle.result());
            feed(oracle, RESTORED + INITIAL + "\033[c");
            assertEquals(CLEAN, oracle.result());
            feed(oracle, "\033[?1c");
            assertEquals(UNKNOWN, oracle.result());
        }
    }

    @Test
    public void graphemeModeAllowsAsciiWitnessButRequiresRestoration() {
        try (final var oracle = ready()) {
            feed(oracle, "\033[?2027hEnter opens Refresh observation");
            assertTrue(oracle.shows(TerminalDisclosureOracle.ScreenWitness.SECRETS));
            assertEquals(UNKNOWN, oracle.result());
            feed(oracle, "\033[?2027l");
            assertEquals(CLEAN, oracle.result());
        }
        try (final var oracle = ready()) {
            feed(oracle, "\033[?2027h\303\251\033[?2027l");
            assertEquals(UNKNOWN, oracle.result());
        }
        try (final var oracle = ready()) {
            feed(oracle, "\033[?2027;25h\033[?2027l");
            assertEquals(UNKNOWN, oracle.result());
        }
    }

    @Test
    public void exactKittyKeyboardPushRequiresMatchingPopWithoutChangingScreen() {
        try (final var oracle = ready()) {
            feed(oracle, "\033[>");
            assertEquals(UNKNOWN, oracle.result());
            feed(oracle, "5uEnter opens Refresh observation");
            assertTrue(oracle.shows(TerminalDisclosureOracle.ScreenWitness.SECRETS));
            assertEquals(UNKNOWN, oracle.finalModesRestored());
            feed(oracle, "\033[<u");
            assertEquals(CLEAN, oracle.result());
        }
        for (final var sequence :
                new String[] {"\033[<u", "\033[>1u", "\033[>5c", "\033[>5u\033[<2u", "\033[>5u\033[>5u\033[<u"}) {
            try (final var oracle = ready()) {
                feed(oracle, sequence);
                assertEquals(UNKNOWN, oracle.disclosure());
            }
        }
    }

    private static TerminalDisclosureOracle ready() {
        final var oracle = create();
        feed(oracle, RESTORED + INITIAL);
        return oracle;
    }

    private static void feed(final TerminalDisclosureOracle oracle, final String output) {
        oracle.accept(bytes(output));
    }

    private static byte[] bytes(final String value) {
        return value.getBytes(StandardCharsets.ISO_8859_1);
    }
}
