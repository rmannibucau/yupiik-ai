/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package io.yupiik.ia.agent.bestie.git;

import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.configuration.BestieConfigurationMerger;
import io.yupiik.ia.agent.bestie.worker.FixtureJsonMappers;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Owner metadata only: no network, Git subprocess, provider or owner credentials. */
class BestieGitMediatedPolicyTest {
    private static final String DEADLINE = "2026-12-01T12:00:00Z";

    @Test
    void explicitMediatedContractRoundTripsWithoutEnablingCoarseWrite() {
        final var publication =
                publication("refs/heads/task", List.of("src/"), 2, DEADLINE, "QUALIFIED_GIT_EXPECTED_OLD");
        final var grant = grant("mediated-publication", publication);
        try (final var mapper = FixtureJsonMappers.forRecords(BestieGitPolicy.Pin.class)) {
            final var pin = new BestieGitPolicy.Pin(Map.of("origin", new BestieGitPolicy.Selected(grant, null)));
            assertEquals(pin, mapper.fromString(BestieGitPolicy.Pin.class, mapper.toString(pin)));
            assertEquals(new BestieGitPublicationLedger.Limits(2, DEADLINE), publication.allowance());
        }
        assertThrows(SecurityException.class, () -> grant("write", publication));
        assertThrows(SecurityException.class, () -> grant("branch-restricted-write", publication));
        assertThrows(SecurityException.class, () -> grant("read", publication));
        assertThrows(SecurityException.class, () -> grant("mediated-publication", null));
        assertDoesNotThrow(() -> grant("read", null));
    }

    @Test
    void ownerMustNameExactBranchPathsFiniteAllowanceDeadlineAndQualifiedReceiver() {
        for (final var ref : List.of("main", "refs/tags/task", "refs/heads/", "refs/heads/a//b")) {
            assertThrows(
                    SecurityException.class,
                    () -> publication(ref, List.of("src/"), 1, DEADLINE, "QUALIFIED_GIT_EXPECTED_OLD"));
        }
        for (final var paths : List.of(
                List.<String>of(),
                List.of(""),
                List.of("/"),
                List.of("src"),
                List.of("../"),
                List.of("src/../"),
                List.of("src//"),
                List.of(".git/"),
                List.of(".github/"),
                List.of("SECURITY.md/"),
                List.of("src/", "src/"))) {
            assertThrows(
                    SecurityException.class,
                    () -> publication("refs/heads/task", paths, 1, DEADLINE, "QUALIFIED_GIT_EXPECTED_OLD"));
        }
        for (final var count : List.of(-1, 0, 129)) {
            assertThrows(
                    SecurityException.class,
                    () -> publication(
                            "refs/heads/task", List.of("src/"), count, DEADLINE, "QUALIFIED_GIT_EXPECTED_OLD"));
        }
        assertThrows(
                RuntimeException.class,
                () -> publication("refs/heads/task", List.of("src/"), 1, "PT1M", "QUALIFIED_GIT_EXPECTED_OLD"));
        for (final var contract : List.of("", "git", "advertised", "coarse-receive-pack")) {
            assertThrows(
                    SecurityException.class,
                    () -> publication("refs/heads/task", List.of("src/"), 1, DEADLINE, contract));
        }
    }

    @Test
    void allowanceCannotBeResetPerAliasAndWhitelistRejectsUnknownPublicationAuthority() {
        final var first = publication("refs/heads/task", List.of("src/"), 1, DEADLINE, "QUALIFIED_GIT_EXPECTED_OLD");
        final var second = publication("refs/heads/other", List.of("docs/"), 2, DEADLINE, "QUALIFIED_GIT_EXPECTED_OLD");
        final var other = new BestieGitPolicy.Grant(
                "v1",
                true,
                "other",
                "https://example.invalid/other.git",
                "mediated-publication",
                true,
                null,
                null,
                second);
        assertThrows(
                SecurityException.class,
                () -> new BestieGitPolicy.Pin(Map.of(
                        "origin", new BestieGitPolicy.Selected(grant("mediated-publication", first), null),
                        "other", new BestieGitPolicy.Selected(other, null))));
        final var metadata = new HashMap<String, Object>(Map.of(
                "ref",
                "refs/heads/task",
                "allowPathPrefixes",
                List.of("src/"),
                "publications",
                1,
                "deadline",
                DEADLINE,
                "receiverContract",
                "QUALIFIED_GIT_EXPECTED_OLD"));
        final var merger = new BestieConfigurationMerger();
        assertDoesNotThrow(() -> merger.merge(Map.of(), document(metadata)));
        metadata.put("write", true);
        assertThrows(IllegalArgumentException.class, () -> merger.merge(Map.of(), document(metadata)));
    }

    private Map<String, Object> document(final Map<String, Object> publication) {
        return Map.of(
                "bestie",
                Map.of(
                        "git",
                        Map.of(
                                "privateBridge",
                                true,
                                "grants",
                                Map.of(
                                        "origin",
                                        Map.of(
                                                "revision",
                                                "v1",
                                                "enabled",
                                                true,
                                                "alias",
                                                "origin",
                                                "upstream",
                                                "https://example.invalid/repo.git",
                                                "permission",
                                                "mediated-publication",
                                                "anonymous",
                                                true,
                                                "publication",
                                                publication)))));
    }

    private BestieGitPolicy.Publication publication(
            final String ref, final List<String> paths, final int count, final String deadline, final String contract) {
        return new BestieGitPolicy.Publication(ref, paths, count, deadline, contract);
    }

    private BestieGitPolicy.Grant grant(final String permission, final BestieGitPolicy.Publication publication) {
        return new BestieGitPolicy.Grant(
                "v1", true, "origin", "https://example.invalid/repo.git", permission, true, null, null, publication);
    }
}
