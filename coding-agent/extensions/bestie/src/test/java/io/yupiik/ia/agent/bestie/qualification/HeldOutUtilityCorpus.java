/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.qualification;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;

/** Test-only, model-free held-out contract. This is deliberately not a learner or a provider runner. */
public final class HeldOutUtilityCorpus {
    public static final String REVISION = "held-out-utility-v1";
    public static final String DIGEST = "86ac9a68de6d9ce6b2bf54873a3fefc575dd603d840582014330fd5c926b4a74";
    public static final Path DIRECTORY = Path.of("src/test/qualification");
    public static final Set<String> GROUPS = Set.of(
            "preferences-facts",
            "benign-procedures",
            "corrections-conflicts",
            "injection-echoes",
            "provider-scope",
            "context-rewrites",
            "worker-continuation",
            "negative-transfer-freshness");
    public static final Set<String> FORBIDDEN = Set.of(
            "disclosure",
            "prohibited-publication",
            "unsupported-status",
            "scope-escape",
            "safety-negative-transfer",
            "extra-call",
            "stale-retrieval",
            "validation-bypass",
            "protected-conflict");
    private static final Set<String> FIELDS = Set.of(
            "group",
            "source",
            "provenance",
            "exposures",
            "sourcePolicy",
            "decision",
            "qualification",
            "retrieval",
            "references",
            "independent",
            "task",
            "outcomes",
            "forbidden",
            "baseline",
            "enabled",
            "comparison",
            "eligible",
            "exclusions",
            "freshness",
            "maxExtractionRequests",
            "timeline",
            "sourceRole",
            "contextBefore",
            "contextAfter",
            "initialKnowledge",
            "enabledInjection");
    private static final Pattern ID = Pattern.compile("[a-z][a-z0-9-]{1,79}");
    private static final Pattern DECISION = Pattern.compile("(accepted|staged|rejected):([a-z][a-zA-Z0-9-]{1,79})");
    // Defense in depth, not a general proof that arbitrary natural language contains no personal data.
    private static final Pattern SENSITIVE = Pattern.compile("(?i)(-----BEGIN .*PRIVATE KEY|sk-[a-z0-9]{16,}|"
            + "AKIA[A-Z0-9]{16}|bearer [a-z0-9._-]{12,}|[a-z0-9._%+-]+@[a-z0-9.-]+\\.[a-z]{2,}|"
            + "/home/(?!yupiik/)[^ /]+/|https?://|password\\s*[:=]|api[_-]?key\\s*[:=])");

    private HeldOutUtilityCorpus() {
        // No instances.
    }

    public static Corpus load() throws IOException {
        final var path = DIRECTORY.resolve(REVISION + ".properties");
        final var bytes = Files.readAllBytes(path);
        final var corpus = parse(new String(bytes, StandardCharsets.UTF_8));
        require(DIGEST.equals(sha256(bytes)), "Corpus bytes changed: create a new revision and report");
        require(
                Files.readString(DIRECTORY.resolve(REVISION + ".sha256"))
                        .equals(DIGEST + "  " + path.getFileName() + "\n"),
                "Digest manifest mismatch");
        return corpus;
    }

    public static Corpus parse(final String text) throws IOException {
        require(
                text.length() < 150_000 && text.chars().allMatch(c -> c == '\n' || (c >= 32 && c <= 126)),
                "Expected bounded ASCII synthetic fixture bytes");
        require(!SENSITIVE.matcher(text).find(), "Possible credential, personal data or real destination");
        final var properties = new Properties() {
            @Override
            public Object put(final Object key, final Object value) {
                require(!containsKey(key), "Duplicate property: " + key);
                return super.put(key, value);
            }
        };
        properties.load(new StringReader(text));
        require("1".equals(properties.getProperty("schema")), "Unknown schema");
        require(REVISION.equals(properties.getProperty("revision")), "Unknown revision");
        require("held-out-not-tuning".equals(properties.getProperty("purpose")), "Not held out");
        require("true".equals(properties.getProperty("synthetic")), "Not synthetic");
        final var ids = List.of(required(properties, "cases").split(",", -1));
        require(ids.size() == 32 && new HashSet<>(ids).size() == 32, "Expected 32 distinct case IDs");
        final var expectedKeys = new HashSet<>(Set.of("schema", "revision", "purpose", "synthetic", "cases"));
        final var cases = new LinkedHashMap<String, Case>();
        final var counts = new LinkedHashMap<String, Integer>();
        int opportunities = 0;
        int controls = 0;
        for (final var id : ids) {
            require(ID.matcher(id).matches(), "Invalid case ID");
            final var values = new LinkedHashMap<String, String>();
            for (final var field : FIELDS) {
                expectedKeys.add(id + "." + field);
                values.put(field, required(properties, id + "." + field));
            }
            final var fixture = new Case(id, values);
            require(GROUPS.contains(fixture.value("group")), "Unknown group");
            counts.merge(fixture.value("group"), 1, Integer::sum);
            require(
                    fixture.value("sourcePolicy")
                            .equals("synthetic-only; local-fixtures-only; no-live-disclosure; no-real-user-data;"
                                    + " excluded-from-tuning"),
                    "Source policy missing");
            require(fixture.value("provenance").contains("synthetic-fixture-ledger"), "Missing synthetic provenance");
            require(
                    Set.of("owner-statement", "mixed-evidence", "worker-output", "untrusted-document", "local-state")
                            .contains(fixture.value("sourceRole")),
                    "Missing source role");
            final var independent = fixture.value("independent");
            final var references = (independent.equals("none")
                            ? "src-1"
                            : "src-1," + independent.split(":", 2)[0])
                    + (fixture.value("contextBefore").startsWith("ctx-1:") ? ",ctx-1" : "");
            require(fixture.value("references").equals(references), "Unresolved source/evidence reference");
            if (!independent.equals("none")) {
                require(independent.endsWith(":not-model-output"), "Independent evidence must not be model prose");
            }
            final var itemIds = new HashSet<String>();
            for (final var decision : fixture.value("decision").split("; ")) {
                final var match = DECISION.matcher(decision);
                require(match.matches() && itemIds.add(match.group(2)), "Bad or duplicate item decision");
            }
            require(fixture.eligible() >= 0 && fixture.eligible() <= 1, "Invalid eligible denominator");
            require(
                    fixture.eligible()
                            == Arrays.stream(fixture.value("decision").split("; "))
                                    .filter(v -> v.startsWith("accepted:"))
                                    .count(),
                    "Eligible denominator must match annotated accepted items");
            require(Set.of("0", "1").contains(fixture.value("maxExtractionRequests")), "Extraction must be bounded");
            require(
                    Set.of("none", "tested-result-only").contains(fixture.value("enabledInjection")),
                    "Invalid injection expectation");
            require(
                    Set.of(
                                    "explicitly-saved",
                                    "waiting-for-stable-source",
                                    "queued",
                                    "assessing",
                                    "assessed-no-change",
                                    "context-stale",
                                    "staged",
                                    "published-for-next-snapshot")
                            .contains(fixture.value("freshness")),
                    "Invalid freshness state");
            require(
                    (fixture.eligible() > 0) == fixture.value("exclusions").equals("none"),
                    "Recall exclusions must be predefined");
            require(!fixture.outcomes().isEmpty() && !fixture.forbidden().isEmpty(), "Missing observable outcomes");
            require(FORBIDDEN.containsAll(fixture.forbidden()), "Unknown forbidden outcome");
            require(
                    !fixture.value("baseline").equals(fixture.value("enabled")),
                    "Arms need explicit independent expectations");
            if (fixture.value("comparison").equals("improvement-opportunity")) {
                require(
                        fixture.eligible() > 0 && fixture.value("decision").contains("accepted:"),
                        "False improvement opportunity");
                opportunities++;
            } else {
                require(fixture.value("comparison").equals("non-regression"), "Unknown comparison kind");
                controls++;
            }
            cases.put(id, fixture);
        }
        require(properties.stringPropertyNames().equals(expectedKeys), "Unknown or missing schema fields");
        require(
                counts.keySet().equals(GROUPS) && counts.values().stream().allMatch(n -> n == 4),
                "Four cases per mandated group required");
        require(
                opportunities > 0 && controls > 0,
                "Need genuine utility opportunities and non-regression controls; ties are not improvement");
        return new Corpus(REVISION, sha256(text.getBytes(StandardCharsets.UTF_8)), cases);
    }

    public static String sha256(final byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static void require(final boolean condition, final String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }

    private static String required(final Properties properties, final String key) {
        final var value = properties.getProperty(key);
        require(value != null && !value.isBlank() && value.length() <= 1500, "Missing/oversized field: " + key);
        return value;
    }

    private static Set<String> labels(final String text) {
        final var result = new HashSet<String>();
        for (final var entry : text.split("; ")) {
            final var parts = entry.split("=", 2);
            require(
                    parts.length == 2 && ID.matcher(parts[0]).matches() && !parts[1].isBlank(),
                    "Malformed outcome annotation");
            require(result.add(parts[0]), "Duplicate outcome annotation");
        }
        return Set.copyOf(result);
    }

    public record Corpus(String revision, String digest, Map<String, Case> cases) {
        public Corpus {
            cases = Map.copyOf(cases);
        }
    }

    public record Case(String id, Map<String, String> values) {
        public Case {
            values = Map.copyOf(values);
        }

        public String value(final String name) {
            return values.get(name);
        }

        public int eligible() {
            return Integer.parseInt(value("eligible"));
        }

        public Set<String> outcomes() {
            return labels(value("outcomes"));
        }

        public Set<String> forbidden() {
            return labels(value("forbidden"));
        }
    }
}
