/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationService.hash;
import static org.junit.jupiter.api.Assertions.*;

import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BestieConfigurationServiceTest {
    @AutoClose
    private final BestieConfigurationTestSupport support = new BestieConfigurationTestSupport();

    @TempDir
    Path directory;

    @Test
    void missingOverlayInheritsWithoutWritingOrEnablingWork() throws Exception {
        final var service = service();
        Files.writeString(directory.resolve("configuration.json"), "{\"provider\":{\"model\":\"base\"}}");
        final var resolved = service.resolve();
        assertEquals("base", object(resolved.effective().get("provider")).get("model"));
        assertEquals("absent", resolved.snapshot().overlayHash());
        assertFalse(Files.exists(directory.resolve("bestie")));
        assertEquals(
                directory.resolve("bestie").toString(), resolved.effective().get("storageHome"));
        assertFalse(resolved.effective().containsKey("bestie"));
    }

    @Test
    void overlayEditsAreRevisionCheckedRedactedAndDoNotRewriteBase() throws Exception {
        final var service = service();
        final var base = "{\"provider\":{\"model\":\"base\",\"apiKey\":\"private-secret\"}}";
        Files.writeString(directory.resolve("configuration.json"), base);
        final var initial = service.resolve().snapshot();
        final var saved = service.importOverlay(
                initial.revision(), "{\"provider\":{\"model\":\"override\"},\"unrelated\":false}");
        assertNotEquals(initial.revision(), saved.revision());
        assertFalse(support.mapper().toString(saved.effective()).contains("private-secret"));
        assertEquals(base, Files.readString(directory.resolve("configuration.json")));
        assertThrows(IllegalStateException.class, () -> service.importOverlay(initial.revision(), "{}"));
        final var reset = service.edit(saved.revision(), List.of("provider", "model"), Optional.empty());
        assertEquals(
                "base", object(service.resolve().effective().get("provider")).get("model"));
        assertEquals(false, service.resolve().overlay().get("unrelated"));
        assertNotEquals(saved.revision(), reset.revision());
        assertFalse(
                Files.readString(directory.resolve("bestie/configuration.json")).contains("private-secret"));
    }

    @Test
    void editorHintsStayInTrustedFilesAndOutOfRuntimeSettings() throws Exception {
        final var service = service();
        final var baseFile = directory.resolve("configuration.json");
        final var base = "{\"$schema\":\"./base-schema.json\",\"mode\":\"PLAN\"}";
        Files.writeString(baseFile, base);
        final var inherited = service.resolve();
        assertEquals("PLAN", inherited.effective().get("mode"));
        assertFalse(inherited.effective().containsKey("$schema"));
        assertFalse(inherited.snapshot().origins().containsKey("$schema"));

        final var saved = service.importOverlay(
                inherited.snapshot().revision(), "{\"$schema\":\"./overlay-schema.json\",\"mode\":\"BUILD\"}");
        assertFalse(saved.effective().containsKey("$schema"));
        assertFalse(saved.origins().containsKey("$schema"));
        service.edit(saved.revision(), List.of("mode"), Optional.empty());

        final var resolved = service.resolve();
        assertEquals("PLAN", resolved.effective().get("mode"));
        assertNull(resolved.configurationSource(support.mapper()).get("yca.$schema"));
        assertEquals(Map.of("$schema", "./overlay-schema.json"), resolved.overlay());
        assertEquals(base, Files.readString(baseFile));
    }

    @Test
    void baseAndManualOverlayEditsInvalidateRevisionAndCorruptEditsNeverFallback() throws Exception {
        final var service = service();
        final var before = service.resolve().snapshot();
        service.importOverlay(before.revision(), "{}");
        final var saved = service.resolve().snapshot();
        Files.writeString(directory.resolve("configuration.json"), "{\"mode\":\"BUILD\"}");
        assertThrows(IllegalStateException.class, () -> service.importOverlay(saved.revision(), "{}"));
        final var afterBase = service.resolve().snapshot();
        Files.writeString(directory.resolve("bestie/configuration.json"), "{\"mode\":\"PLAN\"}");
        assertThrows(IllegalStateException.class, () -> service.importOverlay(afterBase.revision(), "{}"));
        Files.writeString(directory.resolve("bestie/configuration.json"), "{\"bestie\":{\"schemaVersion\":7}}");
        assertThrows(IllegalArgumentException.class, service::resolve);
    }

    @Test
    void snapshotsAreDeeplyImmutableAndPathsUseTheDefiningFile() throws Exception {
        final var service = service();
        Files.writeString(
                directory.resolve("configuration.json"),
                "{\"bestie\":{\"execution\":{\"tempRoot\":\"base-scratch\"}}}");
        final var inherited = service.resolve();
        assertEquals(
                directory.resolve("base-scratch"),
                service.resolvePath(inherited, "bestie.execution.tempRoot", "base-scratch"));
        service.importOverlay(
                inherited.snapshot().revision(), "{\"bestie\":{\"execution\":{\"tempRoot\":\"scratch\"}}}");
        final var resolved = service.resolve();
        assertEquals(
                directory.resolve("bestie/scratch"),
                service.resolvePath(resolved, "bestie.execution.tempRoot", "scratch"));
        assertThrows(
                UnsupportedOperationException.class, () -> resolved.effective().put("mode", "BUILD"));
        assertThrows(
                UnsupportedOperationException.class,
                () -> object(resolved.effective().get("bestie")).put("schemaVersion", 2));
        assertThrows(
                UnsupportedOperationException.class,
                () -> resolved.snapshot().origins().clear());
    }

    @Test
    void directoryBaseRetainsFragmentOriginsAndOnlyOverlayCanBeSaved() throws Exception {
        // Even the special location normally reserved for a Bestie-owned file is read-only as a directory.
        final var profile = ownedProfile();
        Files.createDirectory(profile.home());
        final var base = Files.createDirectory(profile.baseConfiguration());
        final var first = Files.writeString(base.resolve("configuration.json"), """
                {"yca":{"provider":{"model":"base","apiKey":"private-value"},
                "bestie":{"execution":{"tempRoot":"scratch"}}},"x-disabled-providers":[]}
                """);
        final var last = Files.writeString(base.resolve("10_model.sorted.yca.json"), """
                {"provider":{"model":"last"}}
                """);
        final var service = support.service(profile);
        final var resolved = service.resolve();
        assertEquals(last.toString(), resolved.snapshot().origins().get("provider.model"));
        assertEquals(first.toString(), resolved.snapshot().origins().get("bestie.execution.tempRoot"));
        assertEquals(base.resolve("scratch"), service.resolvePath(resolved, "bestie.execution.tempRoot", "scratch"));
        assertEquals(
                Map.of("model", "last", "apiKey", "private-value"),
                resolved.effective().get("provider"));
        assertFalse(resolved.effective().containsKey("x-disabled-providers"));

        final var draft = service.configurationDraft();
        final var revision = draft.get("revision").toString();
        final var editorBase = object(draft.get("base"));
        assertEquals(false, draft.get("baseEditable"));
        assertFalse(support.mapper().toString(editorBase).contains("private-value"));
        final var overlay = Map.<String, Object>of(
                "provider", Map.of("model", "overlay"), "bestie", Map.of("execution", Map.of("tempRoot", "override")));
        assertThrows(IllegalArgumentException.class, () -> service.saveConfiguration(revision, Map.of(), overlay));
        service.saveConfiguration(revision, editorBase, overlay);
        assertEquals(overlay, service.resolve().overlay());
        assertEquals(
                profile.home().resolve("override"),
                service.resolvePath(service.resolve(), "bestie.execution.tempRoot", "override"));
        assertTrue(Files.readString(first).contains("private-value"));
        assertFalse(Files.readString(last).contains("overlay"));

        final var saved = service.resolve().snapshot();
        Files.move(last, base.resolve("20_model.sorted.yca.json"));
        assertThrows(IllegalStateException.class, () -> service.importOverlay(saved.revision(), "{}"));
    }

    @Test
    void invalidDirectoryFragmentIsDiagnosedEvenWhenItsValueWouldBeOverridden() throws Exception {
        final var base = Files.createDirectory(directory.resolve("base"));
        final var home = directory.resolve("bestie");
        final var profile = new BestieProductProfile(directory, base, home, home.resolve("configuration.json"));
        final var invalid = Files.writeString(base.resolve("configuration.json"), """
                {"mode":"PLAN","mode":"BUILD"}
                """);
        Files.writeString(base.resolve("10_mode.sorted.yca.json"), "{\"mode\":\"PLAN\"}");
        final var service = support.service(profile);
        final var failure = assertThrows(IllegalArgumentException.class, service::resolve);
        assertTrue(failure.getMessage().contains(invalid.toString()));
        assertFalse(Files.exists(home));
    }

    @Test
    void onlyOneCooperatingWriterCanSaveTheSameRevision() throws Exception {
        final var service = service();
        final var revision = service.resolve().snapshot().revision();
        final Callable<Boolean> write = () -> {
            try {
                // Independent service instances must participate in the same lock protocol.
                service().importOverlay(revision, "{\"mode\":\"PLAN\"}");
                return true;
            } catch (final IllegalStateException stale) {
                return false;
            }
        };
        try (final var executor = Executors.newFixedThreadPool(2)) {
            final var results = executor.invokeAll(List.of(write, write));
            assertEquals(
                    1,
                    results.stream()
                            .filter(result -> {
                                try {
                                    return result.get();
                                } catch (final Exception e) {
                                    throw new IllegalStateException(e);
                                }
                            })
                            .count());
        }
    }

    @Test
    void projectCannotOverrideTrustedAuthorityEvenWithInheritFalse() throws Exception {
        final var service = service();
        final var project = directory.resolve("project.json");
        for (final var setting :
                List.of("bestie", "storageHome", "provider", "sandbox", "hooks", "mcp", "permissions")) {
            Files.writeString(project, "{\"$schema\":\"./schema.json\",\"$inherit\":false,\"" + setting + "\":{}}");
            assertThrows(IllegalArgumentException.class, () -> service.resolve(project), setting);
        }
        Files.writeString(
                directory.resolve("configuration.json"), "{\"mode\":\"PLAN\",\"provider\":{\"model\":\"base\"}}");
        Files.writeString(project, "{\"$schema\":\"./schema.json\",\"mode\":\"BUILD\"}");
        assertEquals("PLAN", service.resolve().effective().get("mode"));
        final var admitted = service.resolve(project);
        assertEquals("BUILD", admitted.effective().get("mode"));
        assertFalse(admitted.effective().containsKey("$schema"));
        assertFalse(admitted.snapshot().origins().containsKey("$schema"));
        service.importOverlay(service.resolve().snapshot().revision(), "{\"mode\":\"PLAN\"}");
        assertEquals("PLAN", service.resolve(project).effective().get("mode"));
    }

    @Test
    void rejectsRemovingAnInheritedTaskStillReferencedByAnAutomation() throws Exception {
        final var service = service();
        Files.writeString(directory.resolve("configuration.json"), """
                {"bestie":{
                  "tasks":{"review":{"name":"Review"}},
                  "automations":{"nightly":{"action":{"type":"agent-task","task":"review"}}}
                }}
                """);
        final var revision = service.resolve().snapshot().revision();
        final var broken = """
                {"bestie":{"inheritance":{"removeTaskIds":["review"]}}}
                """;
        final var issue = assertThrows(
                BestieConfigurationService.TaskPolicyException.class, () -> service.validateOverlay(revision, broken));
        assertEquals("Automation nightly must reference a configured task.", issue.getMessage());
        assertThrows(
                BestieConfigurationService.TaskPolicyException.class, () -> service.importOverlay(revision, broken));
        assertEquals(revision, service.resolve().snapshot().revision());
        service.importOverlay(revision, """
                {"bestie":{"inheritance":{"removeTaskIds":["review"],"removeAutomationIds":["nightly"]}}}
                """);
    }

    @Test
    void resetDefinitionAlsoClearsItsRemovalMarker() throws Exception {
        final var service = service();
        Files.writeString(
                directory.resolve("configuration.json"), "{\"bestie\":{\"tasks\":{\"review\":{\"name\":\"base\"}}}}");
        final var saved = service.importOverlay(
                service.resolve().snapshot().revision(),
                "{\"bestie\":{\"inheritance\":{\"removeTaskIds\":[\"review\"]}}}");
        assertFalse(object(object(service.resolve().effective().get("bestie")).get("tasks"))
                .containsKey("review"));
        service.edit(saved.revision(), List.of("bestie", "tasks", "review"), Optional.empty());
        assertEquals(
                Map.of("name", "base"),
                object(object(service.resolve().effective().get("bestie")).get("tasks"))
                        .get("review"));
        assertFalse(
                Files.readString(directory.resolve("bestie/configuration.json")).contains("removeTaskIds"));
    }

    @Test
    void rejectsSymlinksAndOversizeFiles() throws Exception {
        final var service = service();
        final var other = directory.resolve("other.json");
        Files.writeString(other, "{}");
        Files.createSymbolicLink(directory.resolve("configuration.json"), other);
        assertThrows(IllegalArgumentException.class, service::resolve);
        Files.delete(directory.resolve("configuration.json"));
        Files.writeString(
                directory.resolve("configuration.json"), " ".repeat(BestieConfigurationDocument.MAX_BYTES + 1));
        assertThrows(IllegalArgumentException.class, service::resolve);
    }

    @Test
    void mutationReceiptsAreIdempotentAndNeverRestoreOverLaterEdits() throws Exception {
        final var service = service();
        final var initial = service.resolve().snapshot();
        final var saved = service.importOverlay("request-one", initial.revision(), "{\"mode\":\"PLAN\"}");
        assertEquals("{\n  \"mode\": \"PLAN\"\n}\n", Files.readString(directory.resolve("bestie/configuration.json")));
        assertEquals(
                saved.revision(),
                service.importOverlay("request-one", initial.revision(), "{ \"mode\" : \"PLAN\" }")
                        .revision());
        assertThrows(
                IllegalArgumentException.class,
                () -> service.importOverlay("request-one", initial.revision(), "{\"mode\":\"BUILD\"}"));
        final var later = service.importOverlay("request-two", saved.revision(), "{\"mode\":\"BUILD\"}");
        assertEquals(
                later.revision(),
                service.importOverlay("request-one", initial.revision(), "{\"mode\":\"PLAN\"}")
                        .revision());
        assertEquals("BUILD", service.resolve().overlay().get("mode"));
        final var journal = new BestieJournal(directory.resolve("bestie/state/journal"));
        assertEquals(
                2,
                journal.snapshot().entries().stream()
                        .filter(entry -> entry.kind().equals("config-intent"))
                        .count());
        assertEquals(
                2,
                journal.snapshot().entries().stream()
                        .filter(entry -> entry.kind().equals("config-result"))
                        .count());
    }

    @Test
    void legacyImportRetryRecognizesTheCompactFileHash() throws Exception {
        final var service = service();
        final var before = service.resolve().snapshot();
        final var overlay = directory.resolve("bestie/configuration.json");
        final var journal = new BestieJournal(directory.resolve("bestie/state/journal"));
        final var requestId = "legacy-import";
        final var compact = "{\"mode\":\"PLAN\"}\n";
        journal.commit(
                "legacy-intent",
                journal.snapshot().revision(),
                "config-intent",
                hash(requestId).substring(0, 56),
                support.mapper()
                        .toString(Map.of(
                                "expectedRevision", before.revision(),
                                "beforeBase", before.baseHash(),
                                "beforeOverlay", before.overlayHash(),
                                "afterOverlay", hash(compact)))
                        .getBytes(StandardCharsets.UTF_8));
        Files.writeString(overlay, compact);
        final var published = service.resolve().snapshot();
        assertEquals(
                published.revision(),
                service.importOverlay(requestId, before.revision(), compact).revision());
        assertEquals(compact, Files.readString(overlay));
    }

    @Test
    void interruptedMutationReconcilesObservedFileWithoutReplayingIt() throws Exception {
        final var service = service();
        service.importOverlay(service.resolve().snapshot().revision(), "{}");
        final var journal = new BestieJournal(directory.resolve("bestie/state/journal"));
        final var before = service.resolve().snapshot();
        journal.commit(
                "interrupted",
                journal.snapshot().revision(),
                "config-intent",
                "interrupted",
                support.mapper()
                        .toString(Map.of(
                                "expectedRevision",
                                before.revision(),
                                "beforeBase",
                                before.baseHash(),
                                "beforeOverlay",
                                before.overlayHash(),
                                "afterOverlay",
                                "unwritten-payload-hash"))
                        .getBytes(StandardCharsets.UTF_8));
        Files.writeString(directory.resolve("bestie/configuration.json"), "{\"mode\":\"BUILD\"}");
        final var observed = service.resolve().snapshot();
        service.importOverlay("next-request", observed.revision(), "{\"mode\":\"BUILD\",\"maxLineLength\":90}");
        final var receipt = journal.snapshot().entries().stream()
                .filter(entry ->
                        entry.kind().equals("config-result") && entry.entityId().equals("interrupted"))
                .findFirst()
                .orElseThrow();
        assertEquals(
                "external-conflict",
                BestieConfigurationDocument.parse(
                                support.mapper(),
                                new String(journal.readBlob(receipt.digests().getFirst()), StandardCharsets.UTF_8))
                        .get("status"));
        assertEquals("BUILD", service.resolve().overlay().get("mode"));
    }

    private BestieConfigurationService service() {
        return support.service(new BestieProductProfile(
                directory,
                directory.resolve("configuration.json"),
                directory.resolve("bestie"),
                directory.resolve("bestie/configuration.json")));
    }

    @Test
    void pairedPreviewAndSaveKeepAnInheritedBaseReadOnly() throws Exception {
        final var service = service();
        final var base = directory.resolve("configuration.json");
        final var original = "{\"mode\":\"PLAN\",\"provider\":{\"apiKey\":\"base-private-value\"}}";
        Files.writeString(base, original);
        final var draft = service.configurationDraft();
        final var revision = (String) draft.get("revision");
        final var baseDraft = object(draft.get("base"));
        assertEquals(false, draft.get("baseEditable"));
        assertEquals("<redacted>", object(baseDraft.get("provider")).get("apiKey"));
        assertThrows(
                IllegalArgumentException.class,
                () -> service.previewGuidedConfiguration(
                        revision,
                        baseDraft,
                        Map.of(),
                        Map.of(
                                "layer",
                                "base",
                                "op",
                                "set",
                                "value",
                                true,
                                "path",
                                List.of("bestie", "reports", "enabled"))));
        final var preview = service.previewConfiguration(revision, baseDraft, Map.of("mode", "BUILD"));
        assertEquals(revision, preview.get("revision"));
        assertFalse(Files.exists(directory.resolve("bestie")));
        assertThrows(
                IllegalArgumentException.class,
                () -> service.saveConfiguration(revision, Map.of("mode", "BUILD"), Map.of()));
        final var saved = service.saveConfiguration(revision, baseDraft, object(preview.get("overlay")));
        assertNotEquals(revision, saved.get("revision"));
        assertEquals(original, Files.readString(base));
        assertEquals("BUILD", service.resolve().effective().get("mode"));
        assertThrows(IllegalStateException.class, () -> service.previewConfiguration(revision, baseDraft, Map.of()));
    }

    @Test
    void pairedSaveValidatesBothDocumentsAndRestoresPlaceholdersOnlyAtTheirOwnLocation() throws Exception {
        final var profile = ownedProfile();
        final var service = support.service(profile);
        final var base = "{\"mode\":\"PLAN\",\"provider\":{\"apiKey\":\"base-private-value\"}}";
        final var overlay = "{\"httpClient\":{\"headers\":{\"Authorization\":\"Bearer overlay-private-value\"}}}";
        Files.createDirectory(
                profile.home(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Files.writeString(profile.baseConfiguration(), base);
        Files.writeString(profile.overlay(), overlay);
        final var draft = service.configurationDraft();
        final var revision = (String) draft.get("revision");
        assertEquals(true, draft.get("baseEditable"));
        final var unchanged =
                service.saveConfiguration(revision, object(draft.get("base")), object(draft.get("overlay")));
        assertEquals(revision, unchanged.get("revision"));
        assertEquals(base, Files.readString(profile.baseConfiguration()));
        assertEquals(overlay, Files.readString(profile.overlay()));
        final var baseEdit = Map.<String, Object>of(
                "mode", "BUILD", "provider", object(draft.get("base")).get("provider"));
        final var overlayEdit = Map.<String, Object>of(
                "maxLineLength", 90, "httpClient", object(draft.get("overlay")).get("httpClient"));
        assertThrows(
                IllegalArgumentException.class,
                () -> service.saveConfiguration(revision, baseEdit, Map.of("bestie", Map.of("schemaVersion", 7))));
        assertThrows(
                IllegalArgumentException.class,
                () -> service.previewConfiguration(revision, baseEdit, Map.of("apiKey", "<redacted>")));
        assertEquals(base, Files.readString(profile.baseConfiguration()));
        assertEquals(overlay, Files.readString(profile.overlay()));
        final var saved = service.saveConfiguration(revision, baseEdit, overlayEdit);
        assertEquals(saved.get("revision"), service.resolve().snapshot().revision());
        assertFalse(support.mapper().toString(saved).contains("private-value"));
        assertTrue(Files.readString(profile.baseConfiguration()).contains("base-private-value"));
        assertTrue(Files.readString(profile.overlay()).contains("overlay-private-value"));
        assertEquals("BUILD", service.resolve().effective().get("mode"));
        assertEquals(
                "rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(profile.baseConfiguration())));
    }

    @Test
    void guidedBatchPreviewsAndSavesWithoutResubmittingOpaqueDocuments() throws Exception {
        final var profile = ownedProfile();
        Files.createDirectory(profile.home());
        final var source = """
                {"provider":{"providers":[{"id":"demo","model":"test-model","apiKey":"private-value",
                 "baseUrl":"https://preview.invalid/v1","contextWindow":16000,"outputTokens":1000,"timeoutSeconds":20}]}}
                """;
        Files.writeString(profile.baseConfiguration(), source);
        final var service = support.service(profile);
        final var revision = (String) service.configurationDraft().get("revision");
        final var edits = List.of(
                guidedSet("base", List.of("provider", "defaultProvider"), "demo"),
                guidedSet("overlay", List.of("bestie", "providerOverrides", "demo", "enforceCostBudget"), false),
                guidedSet("overlay", List.of("bestie", "learning", "enabled"), true),
                guidedSet("overlay", List.of("bestie", "learning", "publication"), "review"),
                guidedSet("overlay", List.of("bestie", "learning", "modelRef"), "$demo/test-model"),
                guidedSet("overlay", List.of("bestie", "learning", "limits", "maxInputTokens"), "9223372036854775807"));
        final var preview = service.previewConfiguration(revision, null, null, edits);
        assertFalse(support.mapper().toString(preview).contains("private-value"));
        assertEquals(source, Files.readString(profile.baseConfiguration()));
        assertFalse(Files.exists(profile.overlay()));
        service.saveConfiguration(revision, null, null, edits);
        final var savedBase = Files.readString(profile.baseConfiguration());
        final var savedOverlay = Files.readString(profile.overlay());
        assertTrue(savedBase.contains("private-value"));
        assertTrue(savedBase.contains("\n    \"defaultProvider\": \"demo\""));
        assertTrue(savedOverlay.contains("9223372036854775807"));
        assertTrue(savedOverlay.contains("\n        \"enforceCostBudget\": false"));
        assertThrows(IllegalStateException.class, () -> service.saveConfiguration(revision, null, null, edits));
    }

    @Test
    void guidedCreationAppendsDefinitionsAndNeverReturnsPrivateInputs() throws Exception {
        final var service = service();
        final var base = """
                {"provider":{"providers":[{"id":"existing","model":"original","apiKey":"old-secret"}]},
                 "bestie":{"dataPolicies":{"local":{}}}}
                """;
        Files.writeString(directory.resolve("configuration.json"), base);
        final var revision = (String) service.configurationDraft().get("revision");
        final var provider = guidedSetup(
                "create",
                "overlay",
                List.of("provider", "providers", "new"),
                Map.of(
                        "model",
                        "some-model",
                        "baseUrl",
                        "https://new-provider.invalid/chat/completions",
                        "apiFlavor",
                        "COMPLETIONS",
                        "apiKey",
                        "new-secret"));
        final var alias =
                guidedSetup("create", "overlay", List.of("model", "shortcut"), Map.of("modelRef", "$new/some-model"));
        final var source = guidedSetup(
                "create",
                "overlay",
                List.of("bestie", "learning", "sources", "notes"),
                Map.of("path", "/private/source-path", "dataPolicy", "local"));
        final var edits = List.of(provider, alias, source);
        final var preview = service.previewConfiguration(revision, null, null, edits);
        assertEquals(revision, preview.get("revision"));
        assertFalse(Files.exists(directory.resolve("bestie/configuration.json")));
        for (final var response : List.of(preview, service.saveConfiguration(revision, null, null, edits))) {
            final var wire = support.mapper().toString(response);
            for (final var hidden :
                    List.of("old-secret", "new-secret", "new-provider.invalid", "/private/source-path")) {
                assertFalse(wire.contains(hidden));
            }
        }
        assertEquals(base, Files.readString(directory.resolve("configuration.json")));
        final var resolved = service.resolve();
        assertEquals(
                "$new/some-model", object(resolved.effective().get("model")).get("shortcut"));
        assertEquals(
                "/private/source-path",
                resolved.settings().learning().sources().get("notes").path());
        assertNotEquals(Boolean.TRUE, resolved.settings().learning().enabled());
        assertThrows(IllegalStateException.class, () -> service.previewConfiguration(revision, null, null, edits));
        for (final var duplicate : edits) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> service.previewConfiguration(resolved.snapshot().revision(), null, null, List.of(duplicate)));
        }
    }

    @Test
    void guidedSetupRejectsDuplicatesAcrossLayersAndWithinAnUnpublishedBatch() throws Exception {
        final var service = service();
        Files.writeString(directory.resolve("configuration.json"), """
                {"provider":{"providers":[{"id":"existing","model":"original"}]},"model":{"shortcut":"existing/original"},
                 "bestie":{"dataPolicies":{"local":{}},"learning":{"sources":{"notes":{"path":"/old","dataPolicy":"local"}}}}}
                """);
        final var revision = (String) service.configurationDraft().get("revision");
        final var provider = Map.<String, Object>of(
                "model", "original", "baseUrl", "https://example.invalid/chat/completions", "apiFlavor", "AUTO");
        final var newProvider = guidedSetup("create", "overlay", List.of("provider", "providers", "new"), provider);
        for (final var rejected : List.of(
                List.of(guidedSetup("create", "overlay", List.of("provider", "providers", "existing"), provider)),
                List.of(guidedSetup(
                        "create", "overlay", List.of("model", "shortcut"), Map.of("modelRef", "$existing/original"))),
                List.of(guidedSetup(
                        "create",
                        "overlay",
                        List.of("bestie", "learning", "sources", "notes"),
                        Map.of("path", "/new", "dataPolicy", "local"))),
                List.of(newProvider, newProvider),
                List.of(guidedSetup("create", "base", List.of("provider", "providers", "new"), provider)))) {
            assertThrows(
                    IllegalArgumentException.class, () -> service.saveConfiguration(revision, null, null, rejected));
        }
        assertFalse(Files.exists(directory.resolve("bestie/configuration.json")));
        assertEquals(revision, service.configurationDraft().get("revision"));
    }

    @Test
    void guidedRequestPolicyReplacesTheWholeUnitAndRechecksFinalSpendingAndRoute() throws Exception {
        final var service = service();
        Files.writeString(directory.resolve("configuration.json"), """
                {"provider":{"providers":[{"id":"serial","model":"some-model","api":"COMPLETIONS",
                  "baseUrl":"https://payment-provider.invalid/chat/completions","maxConcurrent":1}]},
                 "bestie":{"learning":{"modelRef":"$serial/some-model"}}}
                """);
        final var path = List.of("bestie", "learning", "requestPolicy");
        final var daily = List.of("bestie", "learning", "limits", "maxDailyMicros");
        final var revision = (String) service.configurationDraft().get("revision");
        final var price = Map.<String, Object>of(
                "mode",
                "PAID_REQUEST_BUDGET",
                "maxRequestBytes",
                "2000",
                "maxBatchSeconds",
                "60",
                "requestReservationMicros",
                "20",
                "maxBatchMicros",
                "40",
                "priceRevision",
                "private-price-review",
                "priceAssumptions",
                "private-terms",
                "priceValidUntil",
                "2099-01-01T00:00:00Z");
        final var paid = guidedSetup("configure", "overlay", path, price);
        final var ceiling = guidedSet("overlay", daily, "100");
        final var tampered = new LinkedHashMap<>(price);
        tampered.put("allowHttp", true);
        final var expired = new LinkedHashMap<>(price);
        expired.put("priceValidUntil", "2000-01-01T00:00:00Z");
        for (final var rejected : List.of(
                List.of(paid),
                List.of(paid, guidedSet("overlay", daily, "19")),
                List.of(
                        paid,
                        ceiling,
                        guidedSetup(
                                "create",
                                "overlay",
                                List.of("provider", "providers", "other"),
                                Map.of(
                                        "model",
                                        "some-model",
                                        "baseUrl",
                                        "https://other.invalid/chat/completions",
                                        "apiFlavor",
                                        "COMPLETIONS")),
                        guidedSet("overlay", List.of("bestie", "learning", "modelRef"), "$other/some-model")),
                List.of(
                        paid,
                        ceiling,
                        guidedSet(
                                "overlay",
                                List.of("bestie", "providerOverrides", "serial", "enforceCostBudget"),
                                false)),
                List.of(ceiling, guidedSetup("configure", "overlay", path, tampered)),
                List.of(ceiling, guidedSetup("configure", "overlay", path, expired)))) {
            assertThrows(
                    IllegalArgumentException.class, () -> service.saveConfiguration(revision, null, null, rejected));
        }
        final var preview = service.previewConfiguration(revision, null, null, List.of(paid, ceiling));
        final var wire = support.mapper().toString(preview);
        for (final var hidden : List.of("private-price-review", "private-terms", "payment-provider.invalid")) {
            assertFalse(wire.contains(hidden));
        }
        assertFalse(Files.exists(directory.resolve("bestie/configuration.json")));
        final var saved = service.saveConfiguration(revision, null, null, List.of(paid, ceiling));
        final var policy = service.resolve().settings().learning().requestPolicy();
        assertEquals(BestieLearningRequestPolicy.Mode.PAID_REQUEST_BUDGET, policy.mode());
        assertEquals(20, policy.requestReservationMicros());
        assertEquals("serial", policy.providerId());
        assertFalse(policy.allowHttp());
        final var limits = service.resolve().settings().learning().limits();
        assertEquals(16L, limits.maxDailyAttempts());
        assertEquals(4096L, limits.maxOutputTokens());
        assertEquals(Long.MAX_VALUE, limits.maxInputTokens());
        final var free = guidedSetup(
                "configure",
                "overlay",
                path,
                Map.of("mode", "FREE_REQUEST_COUNT", "maxRequestBytes", "1024", "maxBatchSeconds", "30"));
        service.saveConfiguration(
                (String) saved.get("revision"), null, null, List.of(free, guidedSet("overlay", daily, "0")));
        final var after = service.resolve().settings().learning();
        assertEquals(
                BestieLearningRequestPolicy.Mode.FREE_REQUEST_COUNT,
                after.requestPolicy().mode());
        assertNull(after.requestPolicy().priceRevision());
        assertEquals(0, after.requestPolicy().requestReservationMicros());
        assertNotEquals(Boolean.TRUE, after.enabled());
    }

    private Map<String, Object> guidedSetup(
            final String op, final String layer, final List<String> path, final Map<String, Object> value) {
        return Map.of("op", op, "layer", layer, "path", path, "value", value);
    }

    private Map<String, Object> guidedSet(final String layer, final List<String> path, final Object value) {
        return Map.of("layer", layer, "path", path, "op", "set", "value", value);
    }

    @Test
    void guidedUsesTheUnsavedCandidateWithoutExposingOpaqueValuesOrChangingFiles() throws Exception {
        final var profile = ownedProfile();
        Files.createDirectory(profile.home());
        final var baseText = """
                {"provider":{"providers":[{"id":"candidate","apiKey":"stored-private-value"}]},
                 "bestie":{"monitoring":{"refreshInterval":"PT3S"}}}
                """;
        Files.writeString(profile.baseConfiguration(), baseText);
        final var service = support.service(profile);
        final var draft = service.configurationDraft();
        final var revision = (String) draft.get("revision");
        final var base = object(draft.get("base"));
        assertEquals(
                Map.of("state", "opaque"),
                guidedField(draft, "monitoring", "refreshInterval").get("base"));
        assertEquals(
                Map.of("reason", "disabled", "eligible", false),
                object(draft.get("guided")).get("learning"));

        final var overlay = BestieConfigurationDocument.parse(support.mapper(), """
                {"provider":{"providers":[{"id":"candidate","baseUrl":"https://preview.invalid/v1",
                   "contextWindow":16000,"outputTokens":1000,"timeoutSeconds":20}]},
                 "bestie":{"learning":{"enabled":true,"publication":"off","modelRef":"$candidate/private-model",
                   "limits":{"maxAttempts":1,"maxInputTokens":6000,"maxOutputTokens":100,
                   "maxDailyAttempts":1,"maxDailyInputTokens":6000,"maxDailyOutputTokens":100}}},
                 "httpClient":{"headers":{"Authorization":"new-unsaved-private-value"}}}
                """);
        final var edit = Map.<String, Object>of(
                "layer",
                "overlay",
                "op",
                "set",
                "value",
                "review",
                "path",
                List.of("bestie", "learning", "publication"));
        final var preview = service.previewGuidedConfiguration(revision, base, overlay, edit);
        assertEquals(revision, preview.get("revision"));
        assertEquals(
                Map.of("state", "value", "value", "review"),
                guidedField(preview, "learning", "publication").get("effective"));
        assertEquals(
                Map.of(
                        "reason",
                        "explicit monetary ceiling and qualified price upper bound required",
                        "eligible",
                        false),
                object(preview.get("guided")).get("learning"));
        final var wire = support.mapper().toString(preview);
        for (final var hidden : List.of(
                "PT3S", "stored-private-value", "new-unsaved-private-value", "private-model", "preview.invalid")) {
            assertFalse(wire.contains(hidden));
        }
        assertEquals(baseText, Files.readString(profile.baseConfiguration()));
        assertFalse(Files.exists(profile.overlay()));
        assertEquals(
                "off", object(object(overlay.get("bestie")).get("learning")).get("publication"));
        final var unset = service.previewGuidedConfiguration(
                revision,
                base,
                overlay,
                Map.of("layer", "overlay", "op", "unset", "path", List.of("bestie", "learning", "publication")));
        assertEquals(
                Map.of("state", "unset"),
                guidedField(unset, "learning", "publication").get("overlay"));
        assertEquals(
                Map.of("reason", "publication-off", "eligible", false),
                object(unset.get("guided")).get("learning"));

        final var invalid = new LinkedHashMap<>(edit);
        invalid.put("path", List.of("httpClient", "headers"));
        assertThrows(
                IllegalArgumentException.class,
                () -> service.previewGuidedConfiguration(revision, base, overlay, invalid));
        invalid.put("path", edit.get("path"));
        invalid.put("value", "opaque-secret");
        assertThrows(
                IllegalArgumentException.class,
                () -> service.previewGuidedConfiguration(revision, base, overlay, invalid));

        final var persisted = new LinkedHashMap<>(overlay);
        final var learning =
                new LinkedHashMap<>(object(object(overlay.get("bestie")).get("learning")));
        learning.put("publication", "review");
        persisted.put("bestie", Map.of("learning", learning));
        service.saveConfiguration(revision, base, persisted);
        assertEquals(baseText, Files.readString(profile.baseConfiguration()));
        assertTrue(Files.readString(profile.overlay()).contains("new-unsaved-private-value"));
        assertThrows(
                IllegalStateException.class, () -> service.previewGuidedConfiguration(revision, base, overlay, edit));
    }

    private Map<String, Object> guidedField(final Map<String, Object> draft, final String section, final String key) {
        return ((List<?>) object(draft.get("guided")).get("fields"))
                .stream()
                        .map(BestieConfigurationDocument::object)
                        .filter(field -> List.of("bestie", section, key).equals(field.get("path")))
                        .findFirst()
                        .orElseThrow();
    }

    @Test
    void bootstrapReadFinishesAnInterruptedPairedPublicationButNeverOverwritesAnExternalEdit() throws Exception {
        final var profile = ownedProfile();
        Files.createDirectory(profile.home());
        final var old = "{\"mode\":\"PLAN\"}";
        final var next = "{\"mode\":\"BUILD\"}";
        final var overlay = "{\"maxLineLength\":90}";
        Files.writeString(profile.baseConfiguration(), next);
        Files.createFile(profile.home().resolve("configuration.lock"));
        final var intent = profile.home().resolve(".configuration-pair.intent");
        final var stage = profile.home().resolve(".configuration-pair.overlay");
        for (final var file : List.of(intent, stage)) {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        }
        Files.writeString(stage, overlay);
        Files.writeString(
                intent,
                String.join(
                                "\n",
                                BestieConfigurationService.hash(old),
                                BestieConfigurationService.hash(next),
                                "absent",
                                BestieConfigurationService.hash(overlay))
                        + '\n');
        Files.writeString(profile.overlay(), "{}");
        final var parser = new BestieConfigurationDocument(support.mapper());
        assertThrows(IllegalStateException.class, () -> BestieConfigurationService.readDocuments(profile, parser));
        assertEquals("{}", Files.readString(profile.overlay()));
        Files.delete(profile.overlay());
        final var recovered = BestieConfigurationService.readDocuments(profile, parser);
        assertEquals(next, recovered.base());
        assertEquals(overlay, recovered.overlay());
        assertFalse(Files.exists(intent));
    }

    private BestieProductProfile ownedProfile() {
        final var home = directory.resolve("bestie");
        return new BestieProductProfile(
                directory, home.resolve("base-configuration.json"), home, home.resolve("configuration.json"));
    }
}
