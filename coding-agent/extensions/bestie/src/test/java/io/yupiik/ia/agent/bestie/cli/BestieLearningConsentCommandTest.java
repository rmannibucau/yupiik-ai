/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.cli;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationTestSupport;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeCatalog;
import io.yupiik.ia.agent.bestie.knowledge.KnowledgeRecords;
import io.yupiik.ia.agent.bestie.learning.BestieLearningAuthority;
import io.yupiik.ia.agent.bestie.learning.BestieLearningSettings;
import io.yupiik.ia.agent.bestie.report.ArtifactTestSupport;
import io.yupiik.ia.agent.bestie.report.TestStandardStreams;
import io.yupiik.ia.agent.bestie.ui.BestieManagement;
import io.yupiik.ia.agent.core.configuration.ProviderListConfiguration;
import io.yupiik.ia.agent.core.llm.ApiFlavor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieLearningConsentCommandTest {
    private final TestStandardStreams streams = new TestStandardStreams();

    @TempDir
    Path temporary;

    @Test
    void explicitOwnerCanReviewGrantAndRevokeWithoutProviderWiring() throws Exception {
        try (final var fixture = new Fixture(temporary)) {
            final var revision = fixture.records.revision();
            final var review = fixture.review();
            assertEquals(revision, ((Number) review.get("journalRevision")).longValue());
            assertEquals("eligible-not-consent", ((Map<?, ?>) review.get("review")).get("reason"));
            assertNull(fixture.authority.get());
            assertEquals(revision, fixture.records.revision());
            final var id = (String) review.get("reviewId");
            assertEquals(
                    KnowledgeCatalog.claimDigest(fixture.artifacts.mapper().toString(fixture.settings.review())), id);

            final var grantOutput = fixture.run(new BestieLearningConsentCommand.Conf(
                    BestieLearningConsentCommand.Operation.grant,
                    id,
                    revision,
                    "approve-learning",
                    "1970-01-01T00:30:00Z",
                    true));
            assertEquals("grant", grantOutput.get("action"));
            assertEquals(fixture.records.revision(), ((Number) grantOutput.get("journalRevision")).longValue());
            final var grant = fixture.grant();
            assertEquals("private-owner-cli:canonical-owner:grant:approve-learning", grant.authenticatedHumanAction());
            assertEquals(fixture.settings.authorization(), grant.authorization());
            assertFalse(grant.revoked());
            assertNotNull(fixture.authority.get());
            assertEquals(
                    "approve-learning:" + fixture.settings.authorization().revision(),
                    fixture.authority.get().revision());

            final var revokeOutput = fixture.run(new BestieLearningConsentCommand.Conf(
                    BestieLearningConsentCommand.Operation.revoke,
                    null,
                    fixture.records.revision(),
                    "stop-learning",
                    null,
                    true));
            assertEquals("revoke", revokeOutput.get("action"));
            assertEquals(fixture.records.revision(), ((Number) revokeOutput.get("journalRevision")).longValue());
            assertTrue(fixture.grant().revoked());
            assertEquals(
                    "private-owner-cli:canonical-owner:revoke:stop-learning",
                    fixture.grant().authenticatedHumanAction());
            assertNull(fixture.authority.get());
            assertEquals(2, fixture.records.entries("learner-authorization").size());
        }
    }

    @Test
    void grantRequiresOwnerConfirmationCurrentReviewAndExpectedJournalRevision() throws Exception {
        try (final var fixture = new Fixture(temporary)) {
            final var revision = fixture.records.revision();
            final var id = (String) fixture.review().get("reviewId");
            assertThrows(
                    NullPointerException.class,
                    () -> new BestieLearningConsentCommand(
                            new BestieLearningConsentCommand.Conf(null, null, null, null, null, false),
                            null,
                            fixture.settings,
                            fixture.authority,
                            fixture.records,
                            fixture.artifacts.mapper(),
                            streams.stdout()));
            for (final var options : List.of(
                    new BestieLearningConsentCommand.Conf(
                            BestieLearningConsentCommand.Operation.grant,
                            id,
                            revision,
                            "unconfirmed",
                            "1970-01-01T00:30:00Z",
                            false),
                    new BestieLearningConsentCommand.Conf(
                            BestieLearningConsentCommand.Operation.grant,
                            id,
                            null,
                            "missing-revision",
                            "1970-01-01T00:30:00Z",
                            true),
                    new BestieLearningConsentCommand.Conf(
                            BestieLearningConsentCommand.Operation.grant,
                            id,
                            revision,
                            " ",
                            "1970-01-01T00:30:00Z",
                            true),
                    new BestieLearningConsentCommand.Conf(
                            BestieLearningConsentCommand.Operation.grant,
                            "wrong-review",
                            revision,
                            "wrong-review",
                            "1970-01-01T00:30:00Z",
                            true),
                    new BestieLearningConsentCommand.Conf(
                            BestieLearningConsentCommand.Operation.grant, id, revision, "missing-expiry", null, true),
                    new BestieLearningConsentCommand.Conf(
                            BestieLearningConsentCommand.Operation.grant,
                            id,
                            revision,
                            "expired",
                            "1970-01-01T00:00:01Z",
                            true),
                    new BestieLearningConsentCommand.Conf(
                            BestieLearningConsentCommand.Operation.revoke,
                            null,
                            revision,
                            "unconfirmed-revoke",
                            null,
                            false))) {
                assertThrows(IllegalArgumentException.class, () -> fixture.run(options));
                assertEquals(revision, fixture.records.revision());
                assertNull(fixture.authority.get());
            }
            // A configuration revision change must invalidate the reviewed digest, even with no journal mutation.
            Files.writeString(fixture.profile.baseConfiguration(), fixture.document.replace("100000", "100002"));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> fixture.run(new BestieLearningConsentCommand.Conf(
                            BestieLearningConsentCommand.Operation.grant,
                            id,
                            revision,
                            "stale-config",
                            "1970-01-01T00:30:00Z",
                            true)));
            assertEquals(revision, fixture.records.revision());
            assertNull(fixture.authority.get());
            final var currentId = (String) fixture.review().get("reviewId");
            assertNotEquals(id, currentId);
            // A separate owner action advances the journal after review.
            fixture.authority.revoke(
                    "other-owner-action", revision, "private-owner-cli:canonical-owner:revoke:other-owner-action");
            final var changedRevision = fixture.records.revision();
            assertThrows(
                    IllegalStateException.class,
                    () -> fixture.run(new BestieLearningConsentCommand.Conf(
                            BestieLearningConsentCommand.Operation.grant,
                            currentId,
                            revision,
                            "stale-journal",
                            "1970-01-01T00:30:00Z",
                            true)));
            assertThrows(
                    IllegalStateException.class,
                    () -> fixture.run(new BestieLearningConsentCommand.Conf(
                            BestieLearningConsentCommand.Operation.revoke,
                            null,
                            revision,
                            "stale-revoke",
                            null,
                            true)));
            assertEquals(changedRevision, fixture.records.revision());
            assertNull(fixture.authority.get());
        }
    }

    /** Only codecs, configuration and local storage: no provider client or lifecycle is constructed. */
    private static final class Fixture implements AutoCloseable {
        private final TestStandardStreams streams = new TestStandardStreams();
        private final ArtifactTestSupport artifacts;
        private final BestieConfigurationTestSupport configuration;
        private final BestieProductProfile profile;
        private final String document;
        private final KnowledgeRecords records;
        private final BestieLearningSettings settings;
        private final BestieLearningAuthority authority;

        private Fixture(final Path directory) throws Exception {
            artifacts = new ArtifactTestSupport(directory);
            configuration = new BestieConfigurationTestSupport();
            profile = new BestieProductProfile(
                    directory.resolve("yca"),
                    directory.resolve("base.json"),
                    directory.resolve("bestie"),
                    directory.resolve("overlay.json"));
            final var providers = new ProviderListConfiguration(
                    List.of(),
                    "default",
                    "http://127.0.0.1:1/v1/chat/completions",
                    "",
                    "unused-default",
                    ApiFlavor.COMPLETIONS,
                    16000,
                    1024,
                    1,
                    10,
                    "");
            final var fingerprint =
                    BestieLearningSettings.fingerprint(providers.asSingleProvider(), artifacts.mapper());
            document = """
                {"bestie":{"learning":{"enabled":true,"publication":"review","modelRef":"$default/literal-model",
                  "budgetTimezone":"UTC","limits":{"maxAttempts":2,"maxInputTokens":6000,"maxOutputTokens":512,
                  "maxDailyAttempts":8,"maxDailyInputTokens":24000,"maxDailyOutputTokens":12000,"maxDailyMicros":100000,
                  "priceUpperBound":{"modelRef":"$default/literal-model","providerFingerprint":"%s","currency":"USD",
                  "maximumMicrosPerToken":2,"validUntil":"1970-01-01T01:00:00Z"}}}}}
                """.formatted(fingerprint);
            Files.writeString(profile.baseConfiguration(), document);
            records = new KnowledgeRecords(artifacts.journal(), artifacts.mapper());
            settings = new BestieLearningSettings(
                    configuration.service(profile), providers, artifacts.mapper(), artifacts.clock());
            authority = new BestieLearningAuthority(records, artifacts.clock(), settings::authorization);
        }

        private Map<?, ?> review() {
            return run(new BestieLearningConsentCommand.Conf(null, null, null, null, null, false));
        }

        private BestieLearningAuthority.Grant grant() {
            return records.latest("learner-authorization", "current", BestieLearningAuthority.Grant.class)
                    .orElseThrow();
        }

        private Map<?, ?> run(final BestieLearningConsentCommand.Conf options) {
            final var output = streams.capture(() -> {
                new BestieLearningConsentCommand(
                                options,
                                new BestieManagement.Owner("canonical-owner"),
                                settings,
                                authority,
                                records,
                                artifacts.mapper(),
                                streams.stdout())
                        .run();
            });
            return (Map<?, ?>) artifacts.mapper().fromString(Object.class, output);
        }

        @Override
        public void close() {
            try {
                configuration.close();
            } finally {
                artifacts.close();
            }
        }
    }
}
