/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.report;

/** Explicit subprocess entry for the unchanged JVM sanitizer cases, also executable as native code. */
public final class NativeReportSanitizerSuiteFixture {
    private NativeReportSanitizerSuiteFixture() {}

    public static void main(final String[] args) throws Exception {
        var cases = 0;
        for (final var markup : StaticReportSanitizerTest.secrets().toList()) {
            new StaticReportSanitizerTest().rejectsSecretsEvenAcrossTagsAndEntitiesWithoutEchoingInput(markup);
            cases++;
        }
        for (final var markup : StaticReportSanitizerTest.hostile().toList()) {
            new StaticReportSanitizerTest().neverPublishesActiveOrRemoteMarkup(markup);
            cases++;
        }
        for (final var style : StaticReportSanitizerTest.unsupportedStyles().toList()) {
            new StaticReportSanitizerTest().dropsUnrecognizedCssRatherThanTryingToRepairIt(style);
            cases++;
        }
        new StaticReportSanitizerTest().preservesTolerantHtmlTablesFragmentLinksAndNarrowCss();
        new StaticReportSanitizerTest().utf8StructureAndSanitizedExpansionAreBounded();
        new StaticReportSanitizerTest().permitsOnlyFullyDecodedBoundedRasterDataAndReencodesIt();
        new StaticReportSanitizerTest().rendersOnlyEscapedTextAndFixedAttributesEvenWhenEntitiesResembleMarkup();
        new StaticReportSanitizerTest().preservesOnlyClosedCssTokensAndNormalizesCase();
        new StaticReportSanitizerTest().dropsUnboundedStylesAndInvalidFragmentOrTableAttributes();
        new StaticReportSanitizerTest().boundsNodesAttributesSourceAndEscapedOutputAndNeverReturnsAPartialDocument();
        new StaticReportSanitizerTest().unsupportedHtml5ContainersAreNotPromotedButTheirStaticContentRemains();
        new StaticReportSanitizerTest().decodesJpegAndRejectsMismatchedTruncatedAndOversizedRasterPayloads();
        new StaticReportSanitizerTest().preservesMetadataSecretAndControlChecks();
        cases += 10;
        if (cases != 67) {
            throw new AssertionError("Sanitizer case set changed: " + cases);
        }
        System.out.println("SANITIZER_SUITE_PASSED " + cases + " unchanged test cases");
    }
}
