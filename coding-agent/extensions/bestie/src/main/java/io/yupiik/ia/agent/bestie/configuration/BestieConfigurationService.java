/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
package io.yupiik.ia.agent.bestie.configuration;

import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.freeze;
import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationDocument.object;
import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationFiles.identity;
import static io.yupiik.ia.agent.bestie.configuration.BestieConfigurationMerger.SCHEMA_HINT;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.fusion.json.pretty.PrettyJsonMapper;
import io.yupiik.ia.agent.bestie.bootstrap.BestieProductProfile;
import io.yupiik.ia.agent.bestie.learning.BestieLearningSettings;
import io.yupiik.ia.agent.bestie.service.ServiceAdmissionGate;
import io.yupiik.ia.agent.bestie.service.TaskRunCleanup;
import io.yupiik.ia.agent.bestie.storage.BestieJournal;
import io.yupiik.ia.agent.bestie.task.TaskDefinition;
import io.yupiik.ia.agent.bestie.task.TaskProjectMembership;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/** Model-free file service. Reads always revalidate; there is no stale-success fallback. */
@ApplicationScoped
public class BestieConfigurationService {
    private static final String PLACEHOLDER = "<redacted>";
    private static final Set<String> EDITOR_MODES = Set.of("PLAN", "BUILD");
    private final BestieProductProfile profile;
    private final JsonMapper mapper;
    private final BestieConfigurationDocument documents;
    private final PrettyJsonMapper prettyMapper;
    private final BestieRuntimeConfiguration runtime;
    private final BestieConfigurationFiles files;
    private final BestieJournal journal;
    private final BestieConfigurationMerger merger = new BestieConfigurationMerger();

    public BestieConfigurationService(
            final BestieProductProfile profile, final JsonMapper mapper, final BestieRuntimeConfiguration runtime) {
        this(
                profile,
                mapper,
                runtime,
                profile == null ? null : new BestieJournal(profile.home().resolve("state/journal")));
    }

    public BestieConfigurationService(
            final BestieProductProfile profile,
            final JsonMapper mapper,
            final BestieRuntimeConfiguration runtime,
            final BestieJournal journal) {
        this.journal = profile == null ? null : journal.newView();
        this.profile = profile;
        this.mapper = mapper;
        this.documents = new BestieConfigurationDocument(mapper);
        this.prettyMapper = new PrettyJsonMapper(mapper);
        this.runtime = runtime;
        this.files =
                profile == null ? null : new BestieConfigurationFiles(profile, documents, journal.configurationLock());
    }

    /** Trusted bootstrap/runtime data, never an API response. Snapshot below is the redacted projection. */
    public record Resolved(
            Map<String, Object> effective,
            Map<String, Object> overlay,
            Snapshot snapshot,
            BestieRuntimeConfiguration runtimeConfiguration,
            BestieConfiguration settings,
            BestieJwtConfiguration jwt,
            BestieManagementChatConfiguration managementChat) {
        public Resolved(
                final Map<String, Object> effective,
                final Map<String, Object> overlay,
                final Snapshot snapshot,
                final BestieRuntimeConfiguration runtimeConfiguration,
                final BestieConfiguration settings) {
            this(
                    effective,
                    overlay,
                    snapshot,
                    runtimeConfiguration,
                    settings,
                    BestieWebConfiguration.jwt(object(effective.getOrDefault("bestie", Map.of()))),
                    BestieWebConfiguration.chat(object(effective.getOrDefault("bestie", Map.of()))));
        }

        public Resolved {
            effective = object(freeze(effective));
            overlay = object(freeze(overlay));
        }

        /** Factory encoding is separate from the compatible natural JSON export view. */
        public BestieConfigurationSource configurationSource(final JsonMapper mapper) {
            return new BestieConfigurationSource(effective, mapper);
        }
    }

    public record Snapshot(
            String baseHash,
            String overlayHash,
            String revision,
            Map<String, Object> effective,
            Map<String, String> origins,
            Map<String, String> constraints) {
        public Snapshot {
            effective = object(freeze(effective));
            origins = Map.copyOf(origins);
            constraints = Map.copyOf(constraints);
        }
    }

    public Resolved resolve() {
        return resolve(null);
    }

    /** Only explicitly admitted foreground fields are accepted. Background callers use resolve(). */
    public Resolved resolve(final Path foregroundProjectFile) {
        final var pair = files.readPair();
        final var base = pair.effectiveBase(documents);
        final var overlay = parseOrEmpty(pair.overlay());
        final var origins = new LinkedHashMap<String, String>();
        if (pair.directory() == null) {
            origins(base, "", profile.baseConfiguration().toString(), origins);
        } else {
            origins.putAll(pair.directory().origins());
        }
        var inherited = base;
        String projectHash = "absent";
        if (foregroundProjectFile != null) {
            final var text = read(foregroundProjectFile);
            if (text != null) {
                final var project = documents.parse(text);
                inherited = merger.admitForeground(base, project);
                origins(
                        project,
                        "",
                        foregroundProjectFile.toAbsolutePath().normalize().toString(),
                        origins);
                projectHash = hash(text);
            }
        }
        final var projection = projectRuntime(merger.merge(inherited, overlay));
        final var merged = projection.document();
        origins(overlay, "", profile.overlay().toString(), origins);
        origins.put("storageHome", "BESTIE constraint");
        for (final var key : List.of(
                "memory.automaticExtractionEnabled",
                "memory.enabled",
                "memory.compactEnabled",
                "memory.projectMemoryRoot",
                "skills.exclusiveRoots",
                "skills.roots")) {
            origins.put(key, "BESTIE constraint");
        }
        final var baseHash = pair.baseIdentity();
        final var overlayHash = identity(pair.overlay());
        final var revision = revision(pair, projectHash);
        final var immutable = object(freeze(merged));
        return new Resolved(
                immutable,
                overlay,
                new Snapshot(
                        baseHash,
                        overlayHash,
                        revision,
                        object(redact(immutable)),
                        Map.copyOf(origins),
                        Map.of(
                                "product",
                                "BESTIE",
                                "storageHome",
                                profile.home().toString(),
                                "activation",
                                "No learning, jobs or integrations are activated by this service",
                                "reload",
                                "New runtime/session; existing services are not mutated")),
                projection.configuration(),
                projection.settings());
    }

    record BaseDirectory(Map<String, Object> merged, String identity, Map<String, String> origins) {
        @Override
        public String toString() {
            return "Bestie base configuration directory snapshot";
        }
    }

    /** Trusted source snapshot for bootstrap, not a browser/API projection. */
    public record Documents(String base, String overlay, BaseDirectory directory) {
        public Documents(final String base, final String overlay) {
            this(base, overlay, null);
        }

        public Map<String, Object> effectiveBase(final BestieConfigurationDocument parser) {
            return directory != null ? directory.merged() : base == null ? Map.of() : parser.parseBase(base);
        }

        public Path baseParent(final BestieProductProfile profile) {
            return directory != null
                    ? profile.baseConfiguration()
                    : profile.baseConfiguration().getParent();
        }

        private String baseIdentity() {
            return directory != null ? directory.identity() : identity(base);
        }

        private Documents withOverlay(final String text) {
            return new Documents(base, text, directory);
        }

        @Override
        public String toString() {
            return "Bestie configuration source documents";
        }
    }

    /** Bootstrap must see a coherent pair, including on the first read after a process interruption. */
    public static Documents readDocuments(
            final BestieProductProfile profile, final BestieConfigurationDocument parser) {
        return new BestieConfigurationFiles(profile, parser).readPair();
    }

    private String revision(final Documents pair, final String projectHash) {
        return hash("bestie-v1\n" + profile + '\n' + pair.baseIdentity() + '\n' + projectHash + '\n'
                + identity(pair.overlay()));
    }

    /** Complete source documents for the editor; keep placeholders in place to retain stored values. */
    public Map<String, Object> configurationDraft() {
        final var current = files.readPair();
        return editorView(current, revision(current, "absent"));
    }

    /** Validate without publishing the edits. The redacted preview is not a replacement for the submitted objects. */
    public Map<String, Object> previewConfiguration(
            final String revision, final Map<String, Object> base, final Map<String, Object> overlay) {
        return previewConfiguration(revision, base, overlay, List.of());
    }

    public Map<String, Object> previewConfiguration(
            final String revision,
            final Map<String, Object> base,
            final Map<String, Object> overlay,
            final List<Map<String, Object>> edits) {
        final var current = files.readPair();
        return editorView(prepareEditor(revision, current, base, overlay, edits), revision, true);
    }

    /** Validate a single guided edit without publishing it. */
    public Map<String, Object> previewGuidedConfiguration(
            final String revision,
            final Map<String, Object> base,
            final Map<String, Object> overlay,
            final Map<String, Object> operation) {
        return previewConfiguration(revision, base, overlay, List.of(operation));
    }

    /** Publish the validated pair for future readers; does not reload running services or sessions. */
    public Map<String, Object> saveConfiguration(
            final String revision, final Map<String, Object> base, final Map<String, Object> overlay) {
        return saveConfiguration(revision, base, overlay, List.of());
    }

    public Map<String, Object> saveConfiguration(
            final String revision,
            final Map<String, Object> base,
            final Map<String, Object> overlay,
            final List<Map<String, Object>> edits) {
        return withWriter(journal -> {
            final var current = files.unlocked();
            final var prepared = prepareEditor(revision, current, base, overlay, edits);
            final var response = editorView(prepared, revision(prepared, "absent"), true);
            files.publish(current, prepared);
            return response;
        });
    }

    private Documents prepareEditor(
            final String revision,
            final Documents current,
            final Map<String, Object> base,
            final Map<String, Object> overlay,
            final List<Map<String, Object>> edits) {
        requireRevision(revision, current);
        if (edits.size() > 128) {
            throw new IllegalArgumentException("Too many guided configuration edits");
        }
        final var raw = base == null && overlay == null ? current : prepare(revision, current, base, overlay);
        if (edits.isEmpty()) {
            return raw;
        }
        try {
            final var originalBase = editorBase(raw);
            final var originalOverlay = parseOrEmpty(raw.overlay());
            final var hasSetup = edits.stream().anyMatch(it -> isGuidedSetup(it.get("op")));
            var effectiveBase = raw.effectiveBase(documents);
            var merged = merger.merge(effectiveBase, originalOverlay);
            var fields = BestieGuidedConfiguration.fields(originalBase, originalOverlay, merged);
            var editedBase = originalBase;
            var editedOverlay = originalOverlay;
            BestieGuidedConfiguration.Edit policyEdit = null;
            for (final var operation : edits) {
                if (BestieGuidedDefinitions.accepts(operation.get("op"))) {
                    final var definition = BestieGuidedDefinitions.Operation.parse(operation);
                    if (definition.base()) {
                        if (!ownsBase(raw)) {
                            throw new IllegalArgumentException("Inherited base configuration is read-only");
                        }
                        editedBase = definition.apply(editedBase, merged);
                        effectiveBase = definition.apply(effectiveBase, merged);
                    } else {
                        editedOverlay = definition.apply(editedOverlay, merged);
                    }
                    merged = merger.merge(effectiveBase, editedOverlay);
                    definition.requireEffectiveCreation(definition.base() ? editedBase : editedOverlay, merged);
                    fields = BestieGuidedConfiguration.fields(editedBase, editedOverlay, merged);
                    continue;
                }
                final var edit = isGuidedSetup(operation.get("op"))
                        ? BestieGuidedConfiguration.parseSetup(operation, merged, fields)
                        : BestieGuidedConfiguration.parseEdit(operation, fields);
                if (edit.base()) {
                    if (!ownsBase(raw)) {
                        throw new IllegalArgumentException("Inherited base configuration is read-only");
                    }
                    editedBase = edit.apply(editedBase);
                    if (hasSetup) {
                        effectiveBase = edit.apply(effectiveBase);
                    }
                } else {
                    editedOverlay = edit.apply(editedOverlay);
                }
                if (hasSetup) {
                    final var previous = merged;
                    merged = merger.merge(effectiveBase, editedOverlay);
                    if (edit.create()) {
                        edit.requireEffective(merged);
                        edit.preserveDefault(previous, merged);
                    }
                }
                if (edit.configuresRequestPolicy()) {
                    if (policyEdit != null) {
                        throw new IllegalArgumentException("Only one guided request policy edit is allowed");
                    }
                    policyEdit = edit;
                    // Set up missing request-mode limits without relaxing any explicit owner limit.
                    for (final var limit : Map.of(
                                    "maxInputTokens",
                                    Long.MAX_VALUE,
                                    "maxDailyInputTokens",
                                    Long.MAX_VALUE,
                                    "maxDailyOutputTokens",
                                    Long.MAX_VALUE,
                                    "maxDailyAttempts",
                                    16L,
                                    "maxOutputTokens",
                                    BestieLearningLimitsConfiguration.DEFAULT_OUTPUT_TOKENS)
                            .entrySet()) {
                        final var learning = object(object(merged.get("bestie")).get("learning"));
                        if (!object(learning.getOrDefault("limits", Map.of())).containsKey(limit.getKey())) {
                            final var defaultEdit = new BestieGuidedConfiguration.Edit(
                                    edit.base(),
                                    List.of("bestie", "learning", "limits", limit.getKey()),
                                    limit.getValue(),
                                    false);
                            if (edit.base()) {
                                editedBase = defaultEdit.apply(editedBase);
                                effectiveBase = defaultEdit.apply(effectiveBase);
                            } else {
                                editedOverlay = defaultEdit.apply(editedOverlay);
                            }
                        }
                    }
                    merged = merger.merge(effectiveBase, editedOverlay);
                }
                if (hasSetup) {
                    fields = BestieGuidedConfiguration.fields(editedBase, editedOverlay, merged);
                }
            }
            if (policyEdit != null) {
                policyEdit.requireEffective(merged);
                validateGuidedRequestPolicy(merged);
            }
            return new Documents(
                    guidedText(raw.base(), originalBase, editedBase),
                    guidedText(raw.overlay(), originalOverlay, editedOverlay),
                    raw.directory());
        } catch (final RuntimeException invalid) {
            throw new IllegalArgumentException("Invalid guided configuration edits");
        }
    }

    private static boolean isGuidedSetup(final Object op) {
        return "create".equals(op) || "configure".equals(op) || BestieGuidedDefinitions.accepts(op);
    }

    private void validateGuidedRequestPolicy(final Map<String, Object> merged) {
        final var settings = mapper.fromString(BestieConfiguration.class, mapper.toString(merged.get("bestie")));
        final var learning = settings.learning();
        final var policy = learning.requestPolicy();
        final var providers = BestieCandidateProviders.bind(new BestieConfigurationSource(merged, mapper));
        final var provider = providers.providers().stream()
                .filter(it -> policy.providerId().equals(it.id()))
                .findFirst()
                .orElseThrow();
        final var limits = learning.limits();
        if (!("$" + policy.providerId() + "/" + policy.model()).equals(learning.modelRef())
                || !BestieGuidedConfiguration.supportedDialect(provider.api(), provider.baseUrl())
                || limits == null
                || limits.maxDailyMicros() == null
                || limits.maxDailyMicros() < policy.requestReservationMicros()
                || (policy.mode() == BestieLearningRequestPolicy.Mode.PAID_REQUEST_BUDGET
                        && !settings.enforcesCostBudget(provider.id()))) {
            throw new IllegalArgumentException("Invalid guided request policy");
        }
        policy.checkRoute(provider, policy.model());
        policy.checkTime(Clock.systemUTC().instant());
    }

    private String guidedText(
            final String previous, final Map<String, Object> original, final Map<String, Object> edited) {
        if (original.equals(edited)) {
            return previous;
        }
        return configurationText(edited);
    }

    private Documents prepare(
            final String expected,
            final Documents current,
            final Map<String, Object> base,
            final Map<String, Object> overlay) {
        requireRevision(expected, current);
        try {
            final var originalBase = editorBase(current);
            final var originalOverlay = parseOrEmpty(current.overlay());
            final var submittedBase = object(freeze(base));
            final String baseText;
            if (ownsBase(current)) {
                baseText = editorText(current.base(), originalBase, submittedBase);
            } else {
                if (!editorRedact(originalBase).equals(submittedBase)) {
                    throw new IllegalArgumentException("Inherited base configuration is read-only");
                }
                baseText = current.base();
            }
            return new Documents(
                    baseText,
                    editorText(current.overlay(), originalOverlay, object(freeze(overlay))),
                    current.directory());
        } catch (final RuntimeException invalid) {
            // JSON/typed binding exceptions can carry raw candidate values. Do not retain them as causes.
            throw new IllegalArgumentException(
                    "Invalid Bestie configuration draft or modification to a read-only base");
        }
    }

    private String editorText(
            final String originalText, final Map<String, Object> original, final Map<String, Object> candidate) {
        final var restored = restore(candidate, original, editorRedact(original));
        final var normalized = documents.parse(mapper.toString(restored));
        return normalized.equals(original) ? originalText : configurationText(normalized);
    }

    private String configurationText(final Map<String, Object> document) {
        final var text = prettyMapper.toString(document) + '\n';
        checkSize(text);
        return text;
    }

    private static void checkSize(final String text) {
        if (text.getBytes(StandardCharsets.UTF_8).length > BestieConfigurationDocument.MAX_BYTES) {
            throw new IllegalArgumentException("Configuration exceeds size limit");
        }
    }

    private Map<String, Object> editorView(final Documents pair, final String revision) {
        return editorView(pair, revision, false);
    }

    private Map<String, Object> editorView(
            final Documents pair, final String revision, final boolean validatePolicies) {
        try {
            final var base = editorBase(pair);
            final var overlay = parseOrEmpty(pair.overlay());
            final var merged = merger.merge(pair.effectiveBase(documents), overlay);
            final var projection = projectRuntime(merged);
            if (validatePolicies) {
                validateTaskPolicies(projection);
            }
            // Validate that the merged settings can also be represented by the real bootstrap source.
            final var source = new BestieConfigurationSource(merged, mapper);
            source.validateEncodings();
            return Map.of(
                    "revision", revision,
                    "baseEditable", ownsBase(pair),
                    "baseWritable", ownsBase(pair),
                    "basePath", profile.baseConfiguration().toString(),
                    "overlayPath", profile.overlay().toString(),
                    "restartNotice", "Restart Bestie manually to apply settings read at startup.",
                    "base", editorRedact(base),
                    "overlay", editorRedact(overlay),
                    "effective", editorRedact(projection.document()),
                    "guided",
                            Map.of(
                                    "fields", BestieGuidedConfiguration.fields(base, overlay, projection.document()),
                                    "creation", BestieGuidedConfiguration.creation(projection.document()),
                                    "definitions", BestieGuidedDefinitions.metadata(base, overlay),
                                    "learning", learningDiagnostic(projection.settings(), revision, source)));
        } catch (final TaskPolicyException invalid) {
            throw invalid;
        } catch (final RuntimeException invalid) {
            throw new IllegalArgumentException("Invalid Bestie configuration documents");
        }
    }

    private Map<String, Object> learningDiagnostic(
            final BestieConfiguration settings, final String revision, final BestieConfigurationSource source) {
        try {
            final var review = BestieLearningSettings.review(
                    settings, revision, () -> BestieCandidateProviders.bind(source), mapper, Clock.systemUTC());
            // Neither the authorization nor route/fingerprint belongs in the editor response.
            return Map.of("reason", review.reason(), "eligible", review.authorization() != null);
        } catch (final RuntimeException invalid) {
            // Unbindable provider settings may contain credentials. Do not copy exception messages or causes.
            return Map.of(
                    "reason", "unsupported-capability: invalid candidate provider configuration", "eligible", false);
        }
    }

    private void requireRevision(final String expected, final Documents pair) {
        if (!revision(pair, "absent").equals(expected)) {
            throw new IllegalStateException("Stale Bestie configuration revision");
        }
    }

    private record RuntimeProjection(
            BestieRuntimeConfiguration configuration, BestieConfiguration settings, Map<String, Object> document) {}

    private RuntimeProjection projectRuntime(final Map<String, Object> document) {
        // Apply isolation to immutable typed values, never to the live Configuration.
        final var overrides = new LinkedHashMap<String, Object>();
        for (final var key : List.of("storageHome", "memory", "skills")) {
            if (document.containsKey(key)) {
                overrides.put(key, document.get(key));
            }
        }
        final var input = mapper.fromString(BestieRuntimeOverrides.class, mapper.toString(overrides));
        final var constrained = runtime.constrain(profile.home(), input.memory(), input.skills());
        final var settings = mapper.fromString(
                BestieConfiguration.class, mapper.toString(document.getOrDefault("bestie", Map.of())));
        new BestieSettingsValidation().validate(settings);
        return new RuntimeProjection(constrained, settings, merger.projectRuntime(document, constrained.document()));
    }

    private void validateTaskPolicies(final RuntimeProjection projection) {
        final var bestie = object(projection.document().getOrDefault("bestie", Map.of()));
        final var tasks = object(bestie.getOrDefault("tasks", Map.of()));
        final var automations = object(bestie.getOrDefault("automations", Map.of()));
        final var issues = BestieTaskReferences.issues(
                tasks,
                automations,
                object(bestie.getOrDefault("projects", Map.of())),
                object(bestie.getOrDefault("executionPolicies", Map.of())),
                false);
        if (!issues.isEmpty()) {
            throw new TaskPolicyException(String.join(" ", issues));
        }
        if (tasks.values().stream()
                .noneMatch(value -> Boolean.TRUE.equals(object(value).get("independentRuns")))) {
            return;
        }
        final var assignments = new LinkedHashMap<String, String>();
        tasks.forEach((id, value) -> {
            final var fields = object(value);
            if (fields.get("project") instanceof String project) {
                assignments.put(id, project);
            } else if (fields.get("project") != null) {
                assignments.put(id, ""); // Malformed is not equivalent to unassigned.
            }
        });
        automations.forEach((id, value) -> {
            if (value instanceof Map<?, ?> automation
                    && automation.get("action") instanceof Map<?, ?> action
                    && "agent-task".equals(action.get("type"))
                    && action.get("task") == null
                    && action.get("project") != null) {
                assignments.put("automation:" + id, action.get("project") instanceof String project ? project : "");
            }
        });
        final var projects = new LinkedHashMap<String, Supplier<Path>>();
        projection.settings().projects().forEach((id, project) -> {
            if (project.path() != null) {
                projects.put(id, project::directory);
            }
        });
        final var membership = new TaskProjectMembership(projects, assignments);
        tasks.forEach((id, value) -> {
            if (Boolean.TRUE.equals(object(value).get("independentRuns"))) {
                final var task = mapper.fromString(TaskDefinition.class, mapper.toString(value));
                final var reasons = task.independentRunsIneligibilityReasons(membership.isPrivate(id, task.project()));
                if (!reasons.isEmpty()) {
                    throw new TaskPolicyException("Task " + id + ": independentRuns is incompatible with "
                            + String.join(", ", reasons)
                            + (reasons.contains("workspace")
                                    ? ". A reusable workspace requires an unambiguous single-task project; switch"
                                            + " this task to managed or disable independent runs first."
                                    : ""));
                }
            }
        });
    }

    /** Safe diagnostic built only from a validated task ID and fixed eligibility reason codes. */
    public static final class TaskPolicyException extends IllegalArgumentException {
        private TaskPolicyException(final String message) {
            super(message);
        }
    }

    /** Revision-checked import of a complete partial overlay; never writes the inherited base. */
    /** Read-only validation before presenting an overlay for owner approval. Import rechecks under its write lock. */
    public void validateOverlay(final String expectedRevision, final String candidate) {
        final var pair = files.readPair();
        requireRevision(expectedRevision, pair);
        validateTaskPolicies(projectRuntime(merger.merge(pair.effectiveBase(documents), documents.parse(candidate))));
    }

    public Snapshot importOverlay(final String expectedRevision, final String candidate) {
        return importOverlay(UUID.randomUUID().toString(), expectedRevision, candidate);
    }

    /**
     * Idempotent trusted mutation. Recovery inspects actual file identities and never replays a rename.
     * Publication and foreground final admission share the home gate: publication fences later
     * admissions, but does not cancel or wait for already-admitted synchronous invocations.
     * External editors that ignore this gate do not participate in that ordering.
     */
    public Snapshot importOverlay(final String requestId, final String expectedRevision, final String candidate) {
        final var parsed = documents.parse(candidate);
        final var fingerprint = hash(mapper.toString(parsed) + '\n');
        return mutateOverlay(
                requestId, expectedRevision, "overlayImport", fingerprint, current -> configurationText(parsed));
    }

    public Snapshot deleteTask(
            final String requestId, final String revision, final String candidate, final String task) {
        final var parsed = documents.parse(candidate);
        return mutateOverlay(
                requestId,
                revision,
                "taskDeletion",
                hash(task + '\n' + mapper.toString(parsed)),
                current -> configurationText(parsed),
                task);
    }

    /** A revision-bound editor projection, separate from ordinary redacted observations. */
    public Map<String, Object> managementDraft(final String revision, final String page, final String target) {
        final var current = files.readPair();
        requireRevision(revision, current);
        final var overlay = parseOrEmpty(current.overlay());
        if ("settings".equals(page)) {
            return Map.of("overlay", managementRedact(overlay, "", false));
        }
        final var effective = projectRuntime(merger.merge(current.effectiveBase(documents), overlay))
                .document();
        final var definition = managementDefinition(effective, page, target);
        return Map.of(
                "definition",
                "tasks".equals(page)
                        ? BestieTaskEdit.draft(effective, definition)
                        : managementRedact(definition, "", true));
    }

    /** Change only the selected task policy under the existing configuration CAS. */
    public Snapshot setTaskIndependentRuns(
            final String requestId, final String expectedRevision, final String taskId, final boolean independentRuns) {
        return mutateOverlay(
                requestId,
                expectedRevision,
                "taskIndependentRuns",
                hash(mapper.toString(Map.of("task", taskId, "independentRuns", independentRuns))),
                current -> {
                    final var overlay = parseOrEmpty(current.overlay());
                    final var effective = merger.merge(current.effectiveBase(documents), overlay);
                    // Task definitions replace as a unit, including inherited tasks. Copy the raw
                    // effective definition so hidden and future fields survive the one-field edit.
                    final var task = new LinkedHashMap<>(managementDefinition(effective, "tasks", taskId));
                    task.put("independentRuns", independentRuns);
                    return overlayWithDefinition(overlay, "tasks", taskId, task);
                });
    }

    /** Replace only the projected fields of an existing task, leaving its hidden fields in place. */
    public Snapshot editTask(
            final String requestId,
            final String expectedRevision,
            final String taskId,
            final Map<String, Object> draft) {
        final var requestHash = hash(mapper.toString(Map.of("task", taskId, "definition", draft)));
        return mutateOverlay(requestId, expectedRevision, "taskEdit", requestHash, current -> {
            final var overlay = parseOrEmpty(current.overlay());
            final var effective = projectRuntime(merger.merge(current.effectiveBase(documents), overlay))
                    .document();
            final var task = managementDefinition(effective, "tasks", taskId);
            return overlayWithDefinition(
                    overlay, "tasks", taskId, BestieTaskEdit.replaceVisible(effective, task, draft));
        });
    }

    public Snapshot saveManagementDraft(
            final String requestId,
            final String revision,
            final String page,
            final String target,
            final Map<String, Object> draft) {
        final var fingerprint = hash(mapper.toString(Map.of("page", page, "target", target, "draft", draft)));
        return mutateOverlay(requestId, revision, "managementDraft", fingerprint, current -> {
            final var overlay = parseOrEmpty(current.overlay());
            if ("settings".equals(page)) {
                return configurationText(object(restore(draft, overlay, managementRedact(overlay, "", false))));
            }
            if (!"automations".equals(page)) {
                throw new IllegalArgumentException("Unsupported management draft");
            }
            final var effective = projectRuntime(merger.merge(current.effectiveBase(documents), overlay))
                    .document();
            final var original = managementDefinition(effective, page, target);
            return overlayWithDefinition(
                    overlay, page, target, restore(draft, original, managementRedact(original, "", true)));
        });
    }

    /** Disable one existing automation under configuration CAS, without accepting a replacement definition. */
    public Snapshot pauseAutomation(final String requestId, final String revision, final String target) {
        return mutateOverlay(requestId, revision, "automationPause", hash(target), current -> {
            final var overlay = parseOrEmpty(current.overlay());
            final var effective = merger.merge(current.effectiveBase(documents), overlay);
            final var definition = new LinkedHashMap<>(managementDefinition(effective, "automations", target));
            if (!Boolean.TRUE.equals(definition.replace("enabled", false))) {
                throw new IllegalArgumentException("Automation is not enabled");
            }
            return overlayWithDefinition(overlay, "automations", target, definition);
        });
    }

    private String overlayWithDefinition(
            final Map<String, Object> overlay, final String section, final String id, final Object definition) {
        final var updated = new LinkedHashMap<>(overlay);
        final var bestie = new LinkedHashMap<>(object(overlay.getOrDefault("bestie", Map.of())));
        final var definitions = new LinkedHashMap<>(object(bestie.getOrDefault(section, Map.of())));
        definitions.put(id, definition);
        bestie.put(section, definitions);
        updated.put("bestie", bestie);
        return configurationText(updated);
    }

    private static Map<String, Object> managementDefinition(
            final Map<String, Object> effective, final String page, final String target) {
        return object(object(object(effective.getOrDefault("bestie", Map.of())).getOrDefault(page, Map.of()))
                .get(target));
    }

    private Snapshot mutateOverlay(
            final String requestId,
            final String expectedRevision,
            final String fingerprintKey,
            final String fingerprint,
            final Function<Documents, String> candidate) {
        return mutateOverlay(requestId, expectedRevision, fingerprintKey, fingerprint, candidate, null);
    }

    private Snapshot mutateOverlay(
            final String requestId,
            final String expectedRevision,
            final String fingerprintKey,
            final String fingerprint,
            final Function<Documents, String> candidate,
            final String deletedTask) {
        if (requestId == null || requestId.isBlank() || requestId.length() > 256) {
            throw new IllegalArgumentException("A bounded mutation request identity is required");
        }
        final var identity = hash(requestId).substring(0, 56);
        return withWriter(journal -> {
            final var previous = mutation(journal, "config-intent", identity);
            if (previous != null) {
                // Older import intents used the compact file hash as the request fingerprint.
                final var previousFingerprint =
                        "overlayImport".equals(fingerprintKey) && !previous.containsKey("taskEdit")
                                ? previous.getOrDefault("overlayImport", previous.get("afterOverlay"))
                                : previous.get(fingerprintKey);
                if (!Objects.equals(expectedRevision, previous.get("expectedRevision"))
                        || !fingerprint.equals(previousFingerprint)) {
                    throw new IllegalArgumentException("Configuration request identity was reused with different data");
                }
                final var receipt = mutation(journal, "config-result", identity);
                if (receipt != null && "applied".equals(receipt.get("status"))) {
                    // Return a fresh view, never restore the old payload over a subsequent edit.
                    return resolve().snapshot();
                }
                throw new IllegalStateException("Configuration mutation was not applied; use a new request identity");
            }
            final var current = files.unlocked();
            requireRevision(expectedRevision, current);
            final var encoded = candidate.apply(current);
            checkSize(encoded);
            validateTaskPolicies(
                    projectRuntime(merger.merge(current.effectiveBase(documents), documents.parse(encoded))));
            final var intent = new LinkedHashMap<String, Object>();
            intent.put("expectedRevision", expectedRevision);
            intent.put("beforeBase", current.baseIdentity());
            intent.put("beforeOverlay", identity(current.overlay()));
            intent.put("afterOverlay", hash(encoded));
            intent.put(fingerprintKey, fingerprint);
            if (deletedTask != null) {
                final var effective = merger.merge(current.effectiveBase(documents), documents.parse(encoded));
                if (object(object(effective.getOrDefault("bestie", Map.of())).getOrDefault("tasks", Map.of()))
                        .containsKey(deletedTask)) {
                    throw new IllegalArgumentException("Task deletion did not remove the selected definition");
                }
                intent.put("cleanupSequence", TaskRunCleanup.prepareDeletion(journal, mapper, identity, deletedTask));
            }
            commitMutation(journal, "ci-" + identity, "config-intent", identity, intent);
            files.publish(current, current.withOverlay(encoded));
            commitMutation(journal, "cr-" + identity, "config-result", identity, Map.of("status", "applied"));
            return resolve().snapshot();
        });
    }

    @FunctionalInterface
    private interface Write<T> {
        T execute(BestieJournal journal) throws IOException;
    }

    private <T> T withWriter(final Write<T> write) {
        // Gate first: foreground admission and cooperating configuration publication have one order,
        // including when another process owns the runtime. Never acquire the configuration lock before this gate.
        try (final var admission = new ServiceAdmissionGate(profile.home(), journal, mapper).exclusive()) {
            admission.verify();
            files.local.lock();
            try {
                privateDirectory(profile.home());
                final var lockPath = profile.home().resolve("configuration.lock");
                rejectSymlink(lockPath);
                try (final var channel = FileChannel.open(
                                lockPath,
                                StandardOpenOption.CREATE,
                                StandardOpenOption.WRITE,
                                LinkOption.NOFOLLOW_LINKS);
                        final var lock = channel.lock()) {
                    files.recover();
                    reconcileMutations(journal);
                    return write.execute(journal);
                }
            } finally {
                files.local.unlock();
            }
        } catch (final IOException e) {
            throw new UncheckedIOException("Cannot save Bestie configuration", e);
        }
    }

    private void reconcileMutations(final BestieJournal journal) {
        final var state = journal.snapshot();
        for (final var entry : state.entries()) {
            if (!"config-intent".equals(entry.kind()) || mutation(journal, "config-result", entry.entityId()) != null) {
                continue;
            }
            final var intent =
                    documents.parse(new String(journal.readBlob(entry.digests().getFirst()), StandardCharsets.UTF_8));
            final var actual = files.unlocked();
            final var baseHash = actual.baseIdentity();
            final var overlayHash = identity(actual.overlay());
            final String outcome;
            if (overlayHash.equals(intent.get("afterOverlay"))) {
                outcome = "applied";
            } else if (baseHash.equals(intent.get("beforeBase")) && overlayHash.equals(intent.get("beforeOverlay"))) {
                outcome = "not-applied";
            } else {
                // An unrelated edit is not permission to replay the proposed replacement.
                outcome = "external-conflict";
            }
            commitMutation(
                    journal, "cr-" + entry.entityId(), "config-result", entry.entityId(), Map.of("status", outcome));
        }
    }

    private Map<String, Object> mutation(final BestieJournal journal, final String kind, final String identity) {
        final var entry = journal.snapshot().entries().stream()
                .filter(candidate ->
                        candidate.kind().equals(kind) && candidate.entityId().equals(identity))
                .reduce((first, second) -> second)
                .orElse(null);
        return entry == null
                ? null
                : documents.parse(new String(journal.readBlob(entry.digests().getFirst()), StandardCharsets.UTF_8));
    }

    private void commitMutation(
            final BestieJournal journal,
            final String transaction,
            final String kind,
            final String identity,
            final Map<String, Object> content) {
        for (var attempt = 0; attempt < 32; attempt++) {
            try {
                journal.commit(
                        transaction,
                        journal.snapshot().revision(),
                        kind,
                        identity,
                        mapper.toString(content).getBytes(StandardCharsets.UTF_8));
                return;
            } catch (final BestieJournal.JournalException conflict) {
                if (!"stale-revision".equals(conflict.code())) {
                    throw conflict;
                }
            }
        }
        throw new IllegalStateException("Configuration commit contention; no file replacement authorized");
    }

    /** Changes one overlay property while preserving unrelated keys. Empty value means reset to inherited. */
    public Snapshot edit(final String expectedRevision, final List<String> path, final Optional<Object> value) {
        if (path.isEmpty() || path.stream().anyMatch(String::isBlank)) {
            throw new IllegalArgumentException("A non-empty property path is required");
        }
        final var current = resolve();
        if (!current.snapshot().revision().equals(expectedRevision)) {
            throw new IllegalStateException("Stale Bestie configuration revision");
        }
        final var overlay = new LinkedHashMap<>(current.overlay());
        edit(overlay, path, 0, value);
        if (value.isEmpty()) {
            clearRemovalMarker(overlay, path);
        }
        return importOverlay(expectedRevision, mapper.toString(overlay));
    }

    private static void clearRemovalMarker(final Map<String, Object> overlay, final List<String> path) {
        final var collection = String.join(".", path.subList(0, path.size() - 1));
        final var marker =
                switch (collection) {
                    case "bestie.projects" -> "removeProjectIds";
                    case "bestie.executionPolicies" -> "removeExecutionPolicyIds";
                    case "bestie.tasks" -> "removeTaskIds";
                    case "bestie.automations" -> "removeAutomationIds";
                    case "bestie.dataPolicies" -> "removeDataPolicyIds";
                    case "bestie.learning.sources" -> "removeLearningSourceIds";
                    default -> null;
                };
        if (marker == null) {
            return;
        }
        final var bestie = object(overlay.getOrDefault("bestie", Map.of()));
        final var inheritance = object(bestie.getOrDefault("inheritance", Map.of()));
        if (inheritance.get(marker) instanceof List<?> ids) {
            final var remaining =
                    ids.stream().filter(id -> !id.equals(path.getLast())).toList();
            edit(
                    overlay,
                    List.of("bestie", "inheritance", marker),
                    0,
                    remaining.isEmpty() ? Optional.empty() : Optional.of(remaining));
        }
    }

    public Path resolvePath(final Resolved resolved, final String property, final String value) {
        final var path = Path.of(value);
        if (path.isAbsolute()) {
            return path.normalize();
        }
        final var origin = resolved.snapshot().origins().get(property);
        if (origin == null || origin.equals("BESTIE constraint")) {
            throw new IllegalArgumentException("Relative path has no defining configuration file");
        }
        return Path.of(origin).getParent().resolve(path).normalize();
    }

    private static void edit(
            final Map<String, Object> target, final List<String> path, final int index, final Optional<Object> value) {
        final var key = path.get(index);
        if (index == path.size() - 1) {
            if (value.isPresent()) {
                target.put(key, freeze(value.get()));
            } else {
                target.remove(key);
            }
        } else {
            final var child = new LinkedHashMap<>(object(target.getOrDefault(key, Map.of())));
            edit(child, path, index + 1, value);
            if (child.isEmpty()) {
                target.remove(key);
            } else {
                target.put(key, child);
            }
        }
    }

    private boolean ownsBase(final Documents pair) {
        return pair.directory() == null && files.ownsBase();
    }

    private Map<String, Object> editorBase(final Documents pair) {
        return pair.directory() == null
                ? parseOrEmpty(pair.base())
                : pair.directory().merged();
    }

    private Map<String, Object> parseOrEmpty(final String text) {
        return text == null ? Map.of() : documents.parse(text);
    }

    static String read(final Path file) {
        rejectSymlink(file);
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Configuration must be a regular file");
        }
        try (final var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            final var bytes = input.readNBytes(BestieConfigurationDocument.MAX_BYTES + 1);
            if (bytes.length > BestieConfigurationDocument.MAX_BYTES) {
                throw new IllegalArgumentException("Configuration exceeds size limit");
            }
            return StandardCharsets.UTF_8
                    .newDecoder()
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (final NoSuchFileException e) {
            return null;
        } catch (final IOException e) {
            throw new UncheckedIOException("Cannot read configuration: " + file, e);
        }
    }

    static void rejectSymlink(final Path path) {
        for (Path current = path.toAbsolutePath(); current != null; current = current.getParent()) {
            if (Files.isSymbolicLink(current)) {
                throw new IllegalArgumentException("Configuration paths must not contain symlinks");
            }
        }
    }

    private static void privateDirectory(final Path path) throws IOException {
        rejectSymlink(path);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            if (path.getParent() != null && !Files.exists(path.getParent(), LinkOption.NOFOLLOW_LINKS)) {
                privateDirectory(path.getParent());
            }
            try {
                Files.createDirectory(
                        path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            } catch (final FileAlreadyExistsException concurrentCreation) {
                // Another cooperating process can provision it before acquiring the file lock.
            }
        }
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Bestie home must be a directory");
        }
    }

    static String hash(final String value) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static void origins(
            final Object value, final String prefix, final String origin, final Map<String, String> origins) {
        if (value instanceof Map<?, ?> map && !map.isEmpty()) {
            map.forEach((key, child) -> {
                if (!prefix.isEmpty() || !SCHEMA_HINT.equals(key)) {
                    origins(child, prefix.isEmpty() ? key.toString() : prefix + '.' + key, origin, origins);
                }
            });
        } else if (!prefix.isEmpty()) {
            origins.put(prefix, origin);
        }
    }

    private static Object redact(final Object value) {
        if (value instanceof Map<?, ?> map) {
            final var result = new LinkedHashMap<String, Object>();
            map.forEach((key, child) -> {
                // Conservative projection: opaque strings can contain URL credentials, commands and secrets.
                // Preserve only structure, numbers and booleans until schema-specific redaction is integrated.
                result.put(key.toString(), sensitiveKey(key.toString()) ? PLACEHOLDER : redact(child));
            });
            return freeze(result);
        }
        if (value instanceof List<?> list) {
            final var result = new ArrayList<Object>();
            list.forEach(child -> result.add(redact(child)));
            return freeze(result);
        }
        return value instanceof String ? PLACEHOLDER : value;
    }

    private static boolean sensitiveKey(final String key) {
        final var name = key.toLowerCase(Locale.ROOT);
        return name.contains("key")
                || name.contains("secret")
                || name.contains("token")
                || name.contains("header")
                || name.contains("password")
                || name.contains("credential")
                || name.contains("authorization")
                || name.contains("cookie");
    }

    private static Object managementRedact(final Object value, final String path, final boolean automation) {
        if (value instanceof Map<?, ?> map) {
            final var result = new LinkedHashMap<String, Object>();
            map.forEach((key, child) -> {
                final var name = key.toString();
                final var next = path + '/' + name;
                result.put(
                        name,
                        name.contains("/") || (sensitiveKey(name) && !editableNumericLimit(next, child))
                                ? PLACEHOLDER
                                : managementRedact(child, next, automation));
            });
            return result;
        }
        if (value instanceof List<?> list) {
            // Never restore hidden list members by index after a client may have reordered them.
            return list.stream()
                            .map(child -> managementRedact(child, path, automation))
                            .toList()
                            .equals(list)
                    ? list
                    : PLACEHOLDER;
        }
        if (value instanceof String text) {
            if (automation) {
                return switch (path) {
                    case "/trigger/type",
                            "/trigger/instant",
                            "/trigger/anchor",
                            "/trigger/interval",
                            "/trigger/time",
                            "/trigger/timezone",
                            "/trigger/weekdays",
                            "/trigger/expression",
                            "/action/type",
                            "/action/task",
                            "/action/text",
                            "/action/project",
                            "/action/prompt",
                            "/action/executionPolicy",
                            "/action/mode",
                            "/action/agent",
                            "/action/modelRef",
                            "/action/compactionModelRef",
                            "/action/fallbackModelRefs",
                            "/action/skills",
                            "/action/instructions",
                            "/action/limits/maxDuration",
                            "/action/limits/maxInvocationDuration",
                            "/action/continuation/minDelay",
                            "/action/continuation/defaultDelay",
                            "/action/reports/retention" -> text;
                    default -> path.startsWith("/action/inputs/") && path.endsWith("/type") ? text : PLACEHOLDER;
                };
            }
            return switch (path) {
                case "/bestie/monitoring/refreshInterval",
                        "/bestie/execution/dailyLimits/timezone",
                        "/bestie/execution/money/currency",
                        "/bestie/execution/foregroundMode",
                        "/bestie/execution/foregroundTools",
                        "/bestie/reports/retention",
                        "/bestie/reports/http/host",
                        "/bestie/learning/publication",
                        "/bestie/learning/idleGrace",
                        "/bestie/learning/budgetTimezone",
                        "/bestie/knowledge/defaultDataPolicy",
                        "/bestie/retention/maxAge",
                        "/bestie/retention/runs/maxAge",
                        "/bestie/retention/inbox/maxAge",
                        "/bestie/retention/sessions/maxAge",
                        "/bestie/retention/diagnostics/maxAge",
                        "/bestie/retention/proposals/maxAge",
                        "/bestie/retention/backups/maxAge" -> text;
                default -> PLACEHOLDER;
            };
        }
        return editorRedact(value, false);
    }

    private static boolean editableNumericLimit(final String path, final Object value) {
        return value instanceof Number
                && switch (path) {
                    case "/action/limits/maxInputTokens",
                            "/action/limits/maxOutputTokens",
                            "/bestie/execution/dailyLimits/maxInputTokens",
                            "/bestie/execution/dailyLimits/maxOutputTokens",
                            "/bestie/learning/limits/maxInputTokens",
                            "/bestie/learning/limits/maxOutputTokens",
                            "/bestie/learning/limits/maxDailyInputTokens",
                            "/bestie/learning/limits/maxDailyOutputTokens" -> true;
                    default -> false;
                };
    }

    private static Object editorRedact(final Object value) {
        return editorRedact(value, true);
    }

    private static Object editorRedact(final Object value, final boolean root) {
        if (value instanceof Map<?, ?> map) {
            final var result = new LinkedHashMap<String, Object>();
            map.forEach((key, child) -> {
                final var projected =
                        root && "mode".equals(key) && child instanceof String mode && EDITOR_MODES.contains(mode)
                                ? child
                                : sensitiveKey(key.toString()) ? PLACEHOLDER : editorRedact(child, false);
                result.put(key.toString(), projected);
            });
            return freeze(result);
        }
        if (value instanceof List<?> list) {
            // Lists with hidden entries are opaque: index-based restoration could attach a secret to a reordered item.
            return list.stream()
                            .map(child -> editorRedact(child, false))
                            .toList()
                            .equals(list)
                    ? value
                    : PLACEHOLDER;
        }
        if (value instanceof Number number) {
            final var decimal = new BigDecimal(number.toString());
            if (decimal.abs().compareTo(BigDecimal.valueOf(9_007_199_254_740_991L)) > 0
                    || !Double.isFinite(number.doubleValue())
                    || decimal.compareTo(BigDecimal.valueOf(number.doubleValue())) != 0) {
                return PLACEHOLDER;
            }
        }
        return value instanceof String ? PLACEHOLDER : value;
    }

    private static Object restore(final Object candidate, final Object original, final Object redacted) {
        if (PLACEHOLDER.equals(candidate)) {
            if (!PLACEHOLDER.equals(redacted) || original == null) {
                throw new IllegalArgumentException("Redaction placeholder has no source value");
            }
            return original;
        }
        if (candidate instanceof Map<?, ?> map) {
            final var result = new LinkedHashMap<String, Object>();
            final var originals = original instanceof Map<?, ?> previous ? previous : Map.of();
            final var redactions = redacted instanceof Map<?, ?> previous ? previous : Map.of();
            map.forEach((key, child) ->
                    result.put(key.toString(), restore(child, originals.get(key), redactions.get(key))));
            return result;
        }
        if (candidate instanceof List<?> list) {
            return list.stream().map(child -> restore(child, null, null)).toList();
        }
        return candidate;
    }
}
