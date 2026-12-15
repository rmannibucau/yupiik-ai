/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.ia.agent.github.service;

import static java.util.stream.Collectors.toSet;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.fusion.framework.build.api.json.JsonModel;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.github.client.GitHubClient;
import io.yupiik.ia.agent.github.client.RestResponses;
import io.yupiik.ia.agent.github.configuration.FixConfiguration;
import io.yupiik.ia.agent.github.context.UpstreamSnapshot;
import io.yupiik.ia.agent.github.model.AgentResult;
import io.yupiik.ia.agent.github.model.TaskDocument;
import io.yupiik.ia.agent.github.store.MutableTask;
import io.yupiik.ia.agent.github.store.TaskStore;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Host-only existing-PR publication. Recovery maps are durable, versioned host evidence.
 * Every POST is claimed in a short store transaction before transport, and never replayed.
 * An object intent without an acknowledged SHA requires manual recovery. A CAS intent can
 * only be reconciled by reads. This service never removes results or attempt artifacts.
 * Deletions require this service and GitHubClient to share a null-serializing mapper.
 */
@ApplicationScoped
public class FixPublisher {
    private static final Pattern REPOSITORY_NAME =
            Pattern.compile("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}");
    private static final Pattern COMMIT_SHA = Pattern.compile("[0-9a-f]{40}");
    private static final Pattern CSV_SEPARATOR = Pattern.compile(",");

    private static final int FILE_LIMIT = 1024 * 1024;
    private static final int REPLAY_COMMIT_LIMIT = 20;
    private static final String UPDATE_REFS =
            "mutation Fix($input:UpdateRefsInput!) {" + " updateRefs(input:$input) { clientMutationId } }";
    private final GitHubClient github;
    private final TaskStore store;
    private final JsonMapper json;
    private final FixRequestAuthority requests;
    private final FixConfiguration configuration;

    public FixPublisher(
            final GitHubClient github,
            final TaskStore store,
            final JsonMapper json,
            final FixConfiguration configuration) {
        this.github = github;
        this.store = store;
        this.json = json;
        this.requests = new FixRequestAuthority(github, configuration);
        this.configuration = configuration;
    }

    /** Resolves an authorized host request before enqueue; the draft need not have an ID. */
    public Map<String, Object> pinRequest(final TaskDocument draft) {
        return requests.pinRequest(draft);
    }

    /** Pins once before execution; a retry never substitutes a new head for the saved SHA. */
    public Target prepare(final TaskDocument task) {
        final var current = authority(task);
        requests.validateTask(current);
        final var saved = recovery(current, "fixTarget");
        if (saved != null) {
            final var target = target(saved);
            verify(current, target, true);
            return target;
        }
        final var target = target(pinRequest(current));
        return store.transaction(state -> {
            final var mutable = state.task(current.id());
            binding(current, mutable.document());
            final var previous = recovery(mutable.document(), "fixTarget");
            if (previous != null) {
                if (!target(previous).equals(target)) {
                    throw new IllegalStateException("Fix target was already pinned; never repin a moving head");
                }
                return target(previous);
            }
            putRecovery(mutable, "fixTarget", targetMap(target));
            return target;
        });
    }

    /** Uses StrictSolve.baseSha as the expected PR head, title as commit message; body is ignored. */
    public String publish(final TaskDocument task, final AgentResult result) {
        return publish(task, result, () -> false);
    }

    /** Replay requires a fresh host authorization check for the durable request immediately before CAS. */
    public String publish(
            final TaskDocument task, final AgentResult result, final BooleanSupplier requesterAuthorized) {
        final var current = authority(task);
        final var pinned = recovery(current, "fixTarget");
        if (pinned == null) {
            throw new IllegalStateException("prepare must durably pin the fix target before execution");
        }
        final var target = target(pinned);
        final var previous = recovery(current, "fixPublication");
        if (previous != null && previous.containsKey("cas") && previous.containsKey("replay")) {
            return reconcile(current, target, previous);
        }
        requests.validateTask(current);
        requests.policy(target.repository());
        if (result == null
                || !current.id().equals(result.taskId())
                || (result.strictSolve() == null && result.replay() == null)) {
            throw invalid(previous, "Expected correlated structured fix result");
        }
        if (result.replay() != null) {
            if (previous != null && previous.containsKey("cas")) {
                throw new IllegalStateException("Fix CAS already claimed; refusing a different publication protocol");
            }
            if (result.strictSolve() != null) {
                throw new InvalidResult("Expected only one fix publication protocol");
            }
            return publishReplay(current, target, result, requesterAuthorized);
        }
        final var solve = result.strictSolve();
        if (!target.headSha().equals(solve.baseSha())) {
            throw invalid(previous, "Fix base must equal pinned PR head");
        }
        final var title = title(solve.title());
        final var changes = changes(solve.changes());
        final var fingerprint = fingerprint(target, title, changes);
        final var publication = journal(current, target, fingerprint, result);
        if (publication.containsKey("cas")) {
            return reconcile(current, target, publication);
        }
        verify(current, target, true);
        final var commit = github.get(prefix(target) + "/git/commits/" + target.headSha(), RestResponses.Commit.class);
        if (!target.headSha().equals(sha(commit.sha()))) {
            throw new IllegalStateException("Unexpected pinned commit");
        }
        final var baseTree = sha(commit.tree().sha());
        final var tree = writeTree(
                current, target, fingerprint, "", baseTree, changes, new PinnedTreeChanges(github, prefix(target)));
        final var newCommit = object(
                current,
                target,
                fingerprint,
                "commit",
                prefix(target) + "/git/commits",
                new GitHubClient.CommitRequest(title, tree, List.of(target.headSha())));
        // Check PR identity/open state and exact ref immediately before the server-side atomic CAS.
        verify(current, target, true);
        return updateHead(current, target, fingerprint, newCommit, false);
    }

    private String publishReplay(
            final TaskDocument task,
            final Target target,
            final AgentResult result,
            final BooleanSupplier requesterAuthorized) {
        final var manifest = result.replay();
        final var steps = replaySteps(target, manifest);
        replayPolicy(target, requesterAuthorized);
        final var snapshot = replaySnapshot(task, target, manifest.snapshot());
        verifyReplayTarget(task, target, snapshot);
        final var base = forkBase(target, snapshot);
        verifyOriginalRange(target, snapshot, steps);
        final var fingerprint = digest(List.of(targetMap(target), snapshot.evidence(), manifest));
        final var publication = journal(task, target, fingerprint, result, snapshot.evidence());
        if (publication.containsKey("cas")) {
            return reconcile(task, target, publication);
        }

        final var pinned = new PinnedTreeChanges(github, prefix(target));
        var parent = snapshot.tip();
        var baseTree = sha(base.tree().sha());
        for (int i = 0; i < steps.size(); i++) {
            final var step = steps.get(i);
            if (baseTree.equals(step.tree()) != step.changes().isEmpty()) {
                throw new InvalidResult("An empty replay step must declare exactly its parent tree");
            }
            final var stage = "replay-" + i + '-';
            final String tree;
            try {
                tree = step.changes().isEmpty()
                        ? baseTree
                        : writeTree(task, target, fingerprint, stage, baseTree, step.changes(), pinned);
            } catch (final PinnedTreeChanges.UnsupportedChange unsupported) {
                throw new InvalidResult("Replay contains changes the host tree writer cannot represent", unsupported);
            }
            if (!tree.equals(step.tree())) {
                throw new InvalidResult("Reconstructed replay tree differs from the declared tree");
            }
            parent = object(
                    task,
                    target,
                    fingerprint,
                    i == steps.size() - 1 ? "commit" : stage + "commit",
                    prefix(target) + "/git/commits",
                    new GitHubClient.CommitRequest(step.title(), tree, List.of(parent)));
            baseTree = tree;
        }
        if (target.headSha().equals(parent)) {
            throw new InvalidResult("The replay candidate is identical to the original PR head");
        }
        replayPolicy(target, requesterAuthorized);
        verifyReplayTarget(task, target, snapshot);
        return updateHead(task, target, fingerprint, parent, true);
    }

    private void replayPolicy(final Target target, final BooleanSupplier requesterAuthorized) {
        final var managed = target.repository() + ":refs/heads/" + target.branch();
        if (!configuration.replayEnabled()
                || configuration.replayHeadRefs() == null
                || CSV_SEPARATOR
                        .splitAsStream(configuration.replayHeadRefs())
                        .map(String::strip)
                        .noneMatch(managed::equals)) {
            throw new InvalidResult("History replay is disabled or this exact head ref is not bot-managed");
        }
        if (!requesterAuthorized.getAsBoolean()) {
            throw new InvalidResult("The fix requester is no longer authorized to publish a replay");
        }
    }

    private static ReplaySnapshot replaySnapshot(
            final TaskDocument task, final Target target, final String snapshotId) {
        final var binding = FixRequestAuthority.binding(task);
        if (binding == null) {
            throw new InvalidResult("History replay requires a durably bound fix request");
        }
        final UpstreamSnapshot snapshot;
        try {
            snapshot = UpstreamSnapshot.require(task, snapshotId);
        } catch (final IllegalArgumentException unknown) {
            throw new InvalidResult("Replay must reference a broker snapshot from this task attempt", unknown);
        }
        if (!binding.upstreamRef().equals(snapshot.ref())
                || !target.upstreamId().equals(snapshot.repositoryId())
                || !target.upstream().equals(snapshot.repository())) {
            throw new InvalidResult("Replay snapshot must bind the actual pinned PR target");
        }
        return new ReplaySnapshot(snapshot.id(), snapshot.ref(), snapshot.sha());
    }

    private static void requireReplayBinding(
            final TaskDocument expected,
            final TaskDocument current,
            final Target target,
            final Map<String, Object> replay) {
        if (!Objects.equals(expected.attempts(), current.attempts())
                || !Objects.equals(expected.runtimeId(), current.runtimeId())
                || !Objects.equals(FixRequestAuthority.binding(expected), FixRequestAuthority.binding(current))
                || !replay.equals(replaySnapshot(current, target, text(replay, "snapshot"))
                        .evidence())) {
            throw new IllegalStateException("Durable replay authority changed; refusing publication");
        }
    }

    private void verifyReplayTarget(final TaskDocument task, final Target target, final ReplaySnapshot snapshot) {
        try {
            verify(task, target, true);
        } catch (final FixRequestAuthority.StaleBinding stale) {
            throw new InvalidResult("The pull request no longer matches the pinned fix; start a fresh attempt", stale);
        }
        if (!snapshot.tip().equals(upstreamTip(target, snapshot.ref()))) {
            throw new InvalidResult("The upstream target moved; start a fresh fix attempt");
        }
    }

    private String upstreamTip(final Target target, final String ref) {
        final var branch = branch(ref.substring("refs/heads/".length()));
        final var remote = github.get(
                "/repos/" + target.upstream() + "/git/ref/heads/"
                        + URLEncoder.encode(branch, StandardCharsets.UTF_8).replace("+", "%20"),
                RestResponses.Ref.class);
        if (!ref.equals(remote.ref())) {
            throw new IllegalStateException("Unexpected replay upstream ref");
        }
        return sha(remote.object().sha());
    }

    private static List<ReplayStep> replaySteps(final Target target, final AgentResult.Replay manifest) {
        try {
            if (!Integer.valueOf(1).equals(manifest.version())
                    || !target.headSha().equals(manifest.originalHead())
                    || manifest.snapshot() == null
                    || manifest.snapshot().isBlank()
                    || manifest.snapshot().length() > 256
                    || manifest.commits() == null
                    || manifest.commits().isEmpty()
                    || manifest.commits().size() > REPLAY_COMMIT_LIMIT) {
                throw new InvalidResult("Expected a bounded v1 replay of the pinned PR head");
            }
            checkTests(manifest.tests());
            final var steps = new ArrayList<ReplayStep>();
            final var originals = new HashSet<String>();
            long total = 0;
            int paths = 0;
            for (final var entry : manifest.commits()) {
                if (entry == null || !originals.add(sha(entry.original()))) {
                    throw new InvalidResult("Missing or duplicate original replay commit");
                }
                final List<Change> changes =
                        entry.changes() != null && entry.changes().isEmpty() ? List.of() : changes(entry.changes());
                paths += changes.size();
                for (final var change : changes) {
                    final var content = change.content();
                    total += 3L * (content.length() / 4) - (content.endsWith("==") ? 2 : content.endsWith("=") ? 1 : 0);
                }
                if (paths > 100 || total > 4L * FILE_LIMIT) {
                    throw new InvalidResult("Replay exceeds the aggregate change budget");
                }
                steps.add(new ReplayStep(entry.original(), title(entry.title()), sha(entry.tree()), changes));
            }
            return steps;
        } catch (final InvalidResult invalid) {
            throw invalid;
        } catch (final IllegalArgumentException invalid) {
            throw new InvalidResult("Invalid replay commit metadata or file changes", invalid);
        }
    }

    private static void checkTests(final List<AgentResult.ReviewCheck> tests) {
        if (tests == null || tests.size() > 32) {
            throw new InvalidResult("Replay must include a bounded array of test outcomes");
        }
        for (final var check : tests) {
            if (check == null || !bounded(check.name(), 256) || check.status() == null) {
                throw new InvalidResult("Invalid replay test outcome");
            }
            final var valid =
                    switch (check.status()) {
                        case "passed", "failed" ->
                            bounded(check.command(), 2048)
                                    && bounded(check.workingDirectory(), 1024)
                                    && bounded(check.outcome(), 4096)
                                    && check.reason() == null;
                        case "skipped", "blocked" ->
                            bounded(check.reason(), 4096)
                                    && check.outcome() == null
                                    && (check.command() == null || bounded(check.command(), 2048))
                                    && (check.workingDirectory() == null || bounded(check.workingDirectory(), 1024));
                        default -> false;
                    };
            if (!valid) {
                throw new InvalidResult("Invalid replay test outcome");
            }
        }
    }

    private static boolean bounded(final String value, final int limit) {
        return value != null && !value.isBlank() && value.length() <= limit;
    }

    private ReplayGitCommit forkBase(final Target target, final ReplaySnapshot snapshot) {
        final String path = "/git/commits/" + snapshot.tip();
        final var upstream = github.get("/repos/" + target.upstream() + path, ReplayGitCommit.class);
        final ReplayGitCommit fork;
        try {
            fork = github.get(prefix(target) + path, ReplayGitCommit.class);
        } catch (final GitHubClient.HttpException missing) {
            if (missing.status() == 404 && !(missing instanceof GitHubClient.DeferredRequestException)) {
                throw new InvalidResult("The replay base commit is not available in the head repository");
            }
            throw missing;
        }
        if (!snapshot.tip().equals(sha(upstream.sha()))
                || !snapshot.tip().equals(sha(fork.sha()))
                || !sha(upstream.tree().sha()).equals(sha(fork.tree().sha()))) {
            throw new IllegalStateException("Replay base object differs between upstream and head repositories");
        }
        return fork;
    }

    private void verifyOriginalRange(final Target target, final ReplaySnapshot snapshot, final List<ReplayStep> steps) {
        final var comparison = github.get(
                prefix(target) + "/compare/" + snapshot.tip() + "..." + target.headSha() + "?per_page=1",
                RestResponses.Comparison.class);
        if (!snapshot.tip().equals(sha(comparison.base_commit().sha()))) {
            throw new IllegalStateException("Unexpected replay comparison base");
        }
        final var mergeBase = sha(comparison.merge_base_commit().sha());
        var original = target.headSha();
        for (int i = steps.size() - 1; i >= 0; i--) {
            if (mergeBase.equals(original) || !original.equals(steps.get(i).original())) {
                throw new InvalidResult("Replay must list every original PR commit in order");
            }
            final var commit = github.get(prefix(target) + "/git/commits/" + original, ReplayGitCommit.class);
            if (!original.equals(sha(commit.sha()))) {
                throw new IllegalStateException("Unexpected original replay commit");
            }
            if (commit.parents() == null || commit.parents().size() != 1) {
                throw new InvalidResult("Replay v1 requires a complete linear PR history");
            }
            original = sha(commit.parents().getFirst().sha());
        }
        if (!mergeBase.equals(original)) {
            throw new InvalidResult("Replay may not omit original PR commits");
        }
    }

    private String writeTree(
            final TaskDocument current,
            final Target target,
            final String fingerprint,
            final String stage,
            final String baseTree,
            final List<Change> changes,
            final PinnedTreeChanges pinned) {
        final var modes = pinned.modes(
                baseTree,
                changes.stream().map(Change::path).toList(),
                changes.stream().filter(Change::delete).map(Change::path).collect(toSet()));
        // TreeEntry uses the shared transport mapper: omission is not a deletion in GitHub's API.
        if (changes.stream().anyMatch(Change::delete)
                && !json.toString(new GitHubClient.TreeRequest(
                                baseTree, List.of(new GitHubClient.TreeEntry("probe", "100644", "blob", null))))
                        .contains("\"sha\":null")) {
            throw new IllegalStateException("Fix deletion requires a JSON mapper configured to serialize nulls");
        }
        final var entries = new ArrayList<GitHubClient.TreeEntry>();
        for (int i = 0; i < changes.size(); i++) {
            final var change = changes.get(i);
            final var blob = change.delete()
                    ? null
                    : object(
                            current,
                            target,
                            fingerprint,
                            stage + "blob-" + i,
                            prefix(target) + "/git/blobs",
                            new GitHubClient.BlobRequest(change.content(), "base64"));
            entries.add(new GitHubClient.TreeEntry(
                    change.path(), modes.getOrDefault(change.path(), "100644"), "blob", blob));
        }
        return object(
                current,
                target,
                fingerprint,
                stage + "tree",
                prefix(target) + "/git/trees",
                new GitHubClient.TreeRequest(baseTree, entries));
    }

    private String updateHead(
            final TaskDocument current,
            final Target target,
            final String fingerprint,
            final String newCommit,
            final boolean replay) {
        final var input = Map.<String, Object>of(
                "repositoryId",
                target.repositoryId(),
                "refUpdates",
                List.of(Map.of(
                        "name",
                        "refs/heads/" + target.branch(),
                        "beforeOid",
                        target.headSha(),
                        "afterOid",
                        newCommit,
                        "force",
                        replay)),
                "clientMutationId",
                fingerprint);
        final var request = new GitHubClient.GraphqlRequest(UPDATE_REFS, Map.of("input", input));
        claim(current, target, fingerprint, "cas", "/graphql", request);
        // All responses (including errors or transport failure) leave the intent claimed forever.
        // Acknowledgement alone is insufficient: always read back the authoritative ref.
        try {
            github.graphql(UPDATE_REFS, Map.of("input", input), UpdateRefsEnvelope.class);
        } catch (final RuntimeException uncertain) {
            return reconcile(current, target, publication(current.id()));
        }
        return reconcile(current, target, publication(current.id()));
    }

    private static String title(final String title) {
        if (title == null
                || title.isBlank()
                || title.length() > 256
                || title.chars().anyMatch(c -> c < 32 || c == 127)) {
            throw new IllegalArgumentException("Invalid fix commit message");
        }
        return title;
    }

    private static IllegalArgumentException invalid(final Map<String, Object> previous, final String diagnostic) {
        return previous != null && previous.containsKey("cas")
                ? new IllegalArgumentException(diagnostic)
                : new InvalidResult(diagnostic);
    }

    public static final class InvalidResult extends IllegalArgumentException {
        public InvalidResult(final String diagnostic) {
            super(diagnostic);
        }

        private InvalidResult(final String diagnostic, final Throwable cause) {
            super(diagnostic, cause);
        }
    }

    private TaskDocument authority(final TaskDocument supplied) {
        if (supplied == null || supplied.id() == null) {
            throw new IllegalArgumentException("Missing fix task");
        }
        final var saved = store.transaction(state -> state.task(supplied.id()).document());
        binding(supplied, saved);
        return saved;
    }

    private static void binding(final TaskDocument expected, final TaskDocument actual) {
        if (!Objects.equals(expected.id(), actual.id())
                || !Objects.equals(expected.repository(), actual.repository())
                || !Objects.equals(expected.number(), actual.number())
                || expected.kind() != actual.kind()
                || !Objects.equals(expected.sourceType(), actual.sourceType())
                || !Objects.equals(expected.discussionId(), actual.discussionId())) {
            throw new IllegalStateException("Fix caller does not match durable task binding");
        }
    }

    private String verify(final TaskDocument task, final Target target, final boolean exactHead) {
        return requests.verify(task, target, exactHead);
    }

    private String reconcile(final TaskDocument task, final Target target, final Map<String, Object> publication) {
        final var newCommit = sha(TaskStore.map(publication.get("commit")).get("sha"));
        final var replay = publication.containsKey("replay") ? TaskStore.map(publication.get("replay")) : null;
        final var actual = replay == null
                ? verify(task, target, false)
                : newCommit.equals(publication.get("observedHead")) ? newCommit : readReplayHead(target);
        final String observedTip;
        if (replay != null) {
            if (!newCommit.equals(actual)) {
                throw new IllegalStateException(
                        target.headSha().equals(actual)
                                ? "Uncertain replay CAS: head still equals the original SHA; no second rewrite"
                                : "Uncertain replay CAS: unexpected head; manual reconciliation required, no second rewrite");
            }
            // Separate repositories cannot share a lease. Record the post-write observation for the status report.
            edit(task, target, text(publication, "fingerprint"), saved -> {
                saved.put("observedHead", actual);
                return null;
            });
            observedTip = upstreamTip(target, text(replay, "ref"));
        } else {
            observedTip = null;
        }
        if (!newCommit.equals(actual)) {
            final var comparison = github.get(
                    prefix(target) + "/compare/" + newCommit + "..." + actual, RestResponses.Comparison.class);
            if (!"ahead".equals(comparison.status())
                    || !newCommit.equals(sha(comparison.merge_base_commit().sha()))
                    || !newCommit.equals(sha(comparison.base_commit().sha()))) {
                throw new IllegalStateException(
                        "Uncertain fix CAS: no incorporation proof; manual recovery required, no replay");
            }
        }
        edit(task, target, text(publication, "fingerprint"), saved -> {
            saved.put("url", target.url());
            saved.put("observedHead", actual);
            if (replay != null) {
                saved.put("observedUpstream", observedTip);
                saved.put(
                        "upstreamAdvanced",
                        Boolean.TRUE.equals(saved.get("upstreamAdvanced"))
                                || !observedTip.equals(sha(replay.get("tip"))));
            }
            return null;
        });
        return target.url();
    }

    private String readReplayHead(final Target target) {
        final var repo = github.get(prefix(target), RestResponses.Repository.class);
        if (!target.repositoryId().equals(repo.node_id())
                || !target.repository().equals(repo.full_name())) {
            throw new IllegalStateException("Replay reconciliation head repository identity changed");
        }
        final var ref = github.get(
                prefix(target) + "/git/ref/heads/"
                        + URLEncoder.encode(target.branch(), StandardCharsets.UTF_8)
                                .replace("+", "%20"),
                RestResponses.Ref.class);
        if (!("refs/heads/" + target.branch()).equals(ref.ref())) {
            throw new IllegalStateException("Replay reconciliation head ref identity changed");
        }
        return sha(ref.object().sha());
    }

    private Map<String, Object> journal(
            final TaskDocument task, final Target target, final String fingerprint, final AgentResult result) {
        return journal(task, target, fingerprint, result, null);
    }

    private Map<String, Object> journal(
            final TaskDocument task,
            final Target target,
            final String fingerprint,
            final AgentResult result,
            final Map<String, Object> replay) {
        return store.transaction(state -> {
            final var saved = state.task(task.id());
            binding(task, saved.document());
            requireTarget(saved.document(), target);
            final var previous = recovery(saved.document(), "fixPublication");
            if (previous != null) {
                if (!fingerprint.equals(previous.get("fingerprint"))
                        || !targetMap(target).equals(previous.get("target"))
                        || !Objects.equals(replay, previous.get("replay"))) {
                    throw new IllegalStateException("Fix publication result or target changed");
                }
                return previous;
            }
            if (replay != null) {
                requireReplayBinding(task, saved.document(), target, replay);
            }
            final var initial = new LinkedHashMap<String, Object>();
            initial.put("version", 1);
            initial.put("target", targetMap(target));
            initial.put("fingerprint", fingerprint);
            if (replay != null) {
                initial.put("replay", replay);
            }
            saved.result(result);
            putRecovery(saved, "fixPublication", initial);
            return initial;
        });
    }

    private Map<String, Object> publication(final String id) {
        return store.transaction(state -> recovery(state.task(id).document(), "fixPublication"));
    }

    private <T> T edit(
            final TaskDocument task,
            final Target target,
            final String fingerprint,
            final Function<Map<String, Object>, T> operation) {
        return store.transaction(state -> {
            final var saved = state.task(task.id());
            binding(task, saved.document());
            requireTarget(saved.document(), target);
            final var publication =
                    new LinkedHashMap<>(Objects.requireNonNull(recovery(saved.document(), "fixPublication")));
            if (!fingerprint.equals(publication.get("fingerprint"))
                    || !targetMap(target).equals(publication.get("target"))) {
                throw new IllegalStateException("Fix journal binding changed");
            }
            if (!publication.containsKey("cas") && publication.containsKey("replay")) {
                requireReplayBinding(task, saved.document(), target, TaskStore.map(publication.get("replay")));
            }
            final var value = operation.apply(publication);
            putRecovery(saved, "fixPublication", publication);
            return value;
        });
    }

    private void claim(
            final TaskDocument task,
            final Target target,
            final String fingerprint,
            final String stage,
            final String path,
            final GitHubClient.MutationRequest request) {
        edit(task, target, fingerprint, publication -> {
            if (publication.containsKey(stage) || (!stage.equals("cas") && publication.containsKey("cas"))) {
                throw new IllegalStateException("Fix write already claimed; no replay: " + stage);
            }
            publication.put(stage, Map.of("intent", true, "path", path, "request", journalRequest(request)));
            return null;
        });
    }

    private Object journalRequest(final GitHubClient.MutationRequest request) {
        // The store mapper can omit null model fields. Deletion evidence must still contain sha:null,
        // exactly like the null-serializing transport, without a serialize/parse roundtrip.
        if (request instanceof GitHubClient.TreeRequest tree
                && tree.tree().stream().anyMatch(entry -> entry.sha() == null)) {
            return Map.of(
                    "base_tree", tree.base_tree(),
                    "tree",
                            tree.tree().stream()
                                    .map(entry -> {
                                        final var value = new LinkedHashMap<String, Object>();
                                        value.put("path", entry.path());
                                        value.put("mode", entry.mode());
                                        value.put("type", entry.type());
                                        value.put("sha", entry.sha());
                                        return value;
                                    })
                                    .toList());
        }
        return request;
    }

    private String object(
            final TaskDocument task,
            final Target target,
            final String fingerprint,
            final String stage,
            final String path,
            final GitHubClient.MutationRequest request) {
        final var prior = publication(task.id()).get(stage);
        if (prior != null) {
            final var value = TaskStore.map(prior);
            if (value.containsKey("sha")) {
                return sha(value.get("sha"));
            }
            throw new IllegalStateException("Uncertain fix object requires manual recovery; no replay: " + stage);
        }
        claim(task, target, fingerprint, stage, path, request);
        final String value;
        try {
            value = sha(github.post(path, request, RestResponses.ObjectId.class).sha());
        } catch (final RuntimeException uncertain) {
            throw new IllegalStateException(
                    "Uncertain fix object requires manual recovery; no replay: " + stage, uncertain);
        }
        edit(task, target, fingerprint, publication -> {
            final var acknowledged = new LinkedHashMap<>(TaskStore.map(publication.get(stage)));
            acknowledged.put("sha", value);
            publication.put(stage, acknowledged);
            return null;
        });
        return value;
    }

    private static List<Change> changes(final List<AgentResult.Change> changes) {
        if (changes == null || changes.isEmpty() || changes.size() > 100) {
            throw new IllegalArgumentException("Expected 1 to 100 fix changes");
        }
        final var paths = new HashSet<String>();
        final var result = new ArrayList<Change>();
        long total = 0;
        for (final var change : changes) {
            if (change == null
                    || (change.unknown() != null && !change.unknown().isEmpty())
                    || change.delete() == null) {
                throw new IllegalArgumentException("Unknown fix attributes or missing delete flag");
            }
            path(change.path());
            if (!paths.add(change.path())) {
                throw new IllegalArgumentException("Duplicate fix path");
            }
            final var content = change.delete() && change.content() == null ? "" : change.content();
            if (content == null || content.length() > 4 * ((FILE_LIMIT + 2) / 3)) {
                throw new IllegalArgumentException("Missing or oversized fix contents");
            }
            final var bytes = Base64.getDecoder().decode(content);
            if (bytes.length > FILE_LIMIT
                    || (total += bytes.length) > 4L * FILE_LIMIT
                    || !Base64.getEncoder().encodeToString(bytes).equals(content)
                    || (change.delete() && !content.isEmpty())) {
                throw new IllegalArgumentException("Invalid canonical base64 fix contents");
            }
            result.add(new Change(change.path(), content, change.delete()));
        }
        for (final var value : paths) {
            for (int slash = value.indexOf('/'); slash >= 0; slash = value.indexOf('/', slash + 1)) {
                if (paths.contains(value.substring(0, slash))) {
                    throw new IllegalArgumentException("Overlapping fix paths");
                }
            }
        }
        return result;
    }

    private static void path(final String value) {
        if (value == null
                || value.isEmpty()
                || value.length() > 1024
                || value.indexOf('\\') >= 0
                || value.indexOf(':') >= 0
                || value.chars().anyMatch(c -> c < 32 || c == 127)
                || value.toLowerCase(Locale.ROOT).equals(".github/workflows")
                || value.toLowerCase(Locale.ROOT).startsWith(".github/workflows/")) {
            throw new IllegalArgumentException("Unsafe fix path");
        }
        for (final var segment : value.split("/", -1)) {
            if (segment.isEmpty()
                    || segment.equals(".")
                    || segment.equals("..")
                    || segment.equalsIgnoreCase(".git")
                    || segment.endsWith(".")
                    || segment.endsWith(" ")
                    || segment.contains("~")) {
                throw new IllegalArgumentException("Unsafe fix path segment");
            }
        }
    }

    static String branch(final String value) {
        path(value);
        if (value.contains("..") || value.contains("@{") || value.chars().anyMatch(c -> " ~^:?*[".indexOf(c) >= 0)) {
            throw new IllegalArgumentException("Unsafe fix branch");
        }
        for (final var segment : value.split("/")) {
            if (segment.startsWith(".") || segment.endsWith(".lock")) {
                throw new IllegalArgumentException("Unsafe fix branch segment");
            }
        }
        return value;
    }

    static String repository(final String value) {
        if (value == null
                || !REPOSITORY_NAME.matcher(value).matches()
                || value.endsWith("/.")
                || value.endsWith("/..")) {
            throw new IllegalArgumentException("Invalid fix repository");
        }
        return value;
    }

    private String fingerprint(final Target target, final String title, final List<Change> changes) {
        // JSON arrays provide unambiguous boundaries; body and all other agent fields have no authority.
        final var fields = new ArrayList<Object>();
        fields.add(targetMap(target));
        fields.add(title);
        for (final var change : changes) {
            fields.add(List.of(change.path(), change.content(), change.delete()));
        }
        return digest(fields);
    }

    private String digest(final Object fields) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256")
                            .digest(json.toString(fields).getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void requireTarget(final TaskDocument task, final Target target) {
        if (!targetMap(target).equals(recovery(task, "fixTarget"))) {
            throw new IllegalStateException("Durable fix target changed");
        }
    }

    private static Map<String, Object> recovery(final TaskDocument task, final String key) {
        return task.recovery() == null || !task.recovery().containsKey(key)
                ? null
                : TaskStore.map(task.recovery().get(key));
    }

    private static void putRecovery(final MutableTask task, final String key, final Map<String, Object> value) {
        final var recovery =
                task.recovery() == null ? new LinkedHashMap<String, Object>() : new LinkedHashMap<>(task.recovery());
        recovery.put(key, value);
        task.recovery(recovery);
    }

    static Map<String, Object> targetMap(final Target target) {
        final var map = new LinkedHashMap<String, Object>();
        map.put("version", "1");
        map.put("repositoryId", target.repositoryId());
        map.put("repository", target.repository());
        map.put("branch", target.branch());
        map.put("headSha", target.headSha());
        map.put("upstreamId", target.upstreamId());
        map.put("upstream", target.upstream());
        map.put("number", Long.toString(target.number()));
        map.put("pullRequestId", target.pullRequestId());
        map.put("url", target.url());
        return map;
    }

    static Target target(final Map<String, Object> map) {
        if (!"1".equals(map.get("version"))) {
            throw new IllegalStateException("Unsupported fix target version");
        }
        return new Target(
                text(map, "repositoryId"),
                repository(text(map, "repository")),
                branch(text(map, "branch")),
                sha(map.get("headSha")),
                text(map, "upstreamId"),
                repository(text(map, "upstream")),
                Long.parseLong(text(map, "number")),
                text(map, "pullRequestId"),
                text(map, "url"));
    }

    static String text(final Map<String, Object> map, final String key) {
        if (!(map.get(key) instanceof String value) || value.isBlank()) {
            throw new IllegalArgumentException("Expected nonempty string: " + key);
        }
        return value;
    }

    static String sha(final Object value) {
        if (!(value instanceof String text) || !COMMIT_SHA.matcher(text).matches()) {
            throw new IllegalArgumentException("Expected full lowercase SHA-1");
        }
        return text;
    }

    static String prefix(final Target target) {
        return "/repos/" + target.repository();
    }

    public record Target(
            String repositoryId,
            String repository,
            String branch,
            String headSha,
            String upstreamId,
            String upstream,
            long number,
            String pullRequestId,
            String url) {}

    private record Change(String path, String content, boolean delete) {}

    private record ReplayStep(String original, String title, String tree, List<Change> changes) {}

    private record ReplaySnapshot(String id, String ref, String tip) {
        Map<String, Object> evidence() {
            final var evidence = new LinkedHashMap<String, Object>();
            evidence.put("snapshot", id);
            evidence.put("ref", ref);
            evidence.put("tip", tip);
            return evidence;
        }
    }

    @JsonModel
    public record ReplayGitCommit(String sha, RestResponses.ObjectId tree, List<RestResponses.ObjectId> parents) {}

    // The fixed updateRefs operation selects only clientMutationId, never repository data.
    @JsonModel
    public record UpdateRefsEnvelope(UpdateRefsData data) {}

    @JsonModel
    public record UpdateRefsData(UpdateRefsResult updateRefs) {}

    @JsonModel
    public record UpdateRefsResult(String clientMutationId) {}
}
