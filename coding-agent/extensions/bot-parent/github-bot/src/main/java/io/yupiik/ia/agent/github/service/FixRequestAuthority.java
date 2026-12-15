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

import static io.yupiik.ia.agent.github.service.FixPublisher.branch;
import static io.yupiik.ia.agent.github.service.FixPublisher.prefix;
import static io.yupiik.ia.agent.github.service.FixPublisher.repository;
import static io.yupiik.ia.agent.github.service.FixPublisher.sha;
import static io.yupiik.ia.agent.github.service.FixPublisher.target;
import static io.yupiik.ia.agent.github.service.FixPublisher.targetMap;

import io.yupiik.fusion.framework.api.scope.ApplicationScoped;
import io.yupiik.ia.agent.github.client.GitHubClient;
import io.yupiik.ia.agent.github.client.RestResponses;
import io.yupiik.ia.agent.github.configuration.FixConfiguration;
import io.yupiik.ia.agent.github.model.TaskDocument;
import io.yupiik.ia.agent.github.model.TaskKind;
import io.yupiik.ia.agent.github.service.FixPublisher.Target;
import io.yupiik.ia.agent.github.store.TaskStore;
import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Host-only request authority shared by trigger pinning and publication, never exposed to an agent. */
@ApplicationScoped
public class FixRequestAuthority {
    static final class StaleBinding extends IllegalStateException {
        private StaleBinding(final String message) {
            super(message);
        }
    }

    private final GitHubClient github;
    private final FixConfiguration configuration;

    public FixRequestAuthority(final GitHubClient github, final FixConfiguration configuration) {
        this.github = github;
        this.configuration = configuration;
    }

    /** Resolves an authorized host draft without requiring a stored task ID. No store lock is held. */
    public Map<String, Object> pinRequest(final TaskDocument draft) {
        return targetMap(pin(draft, pullValidated(draft)));
    }

    /** Pins both legacy publication and the versioned upstream read grant from the same PR response. */
    public Map<String, Object> pinBindings(final TaskDocument draft) {
        final var pr = pullValidated(draft);
        final var pinned = pin(draft, pr);
        final var binding = new LinkedHashMap<>(targetMap(pinned));
        binding.put("requesterId", requester(draft.actorId()));
        binding.put("upstreamRef", fullBranchRef(pr.base().ref()));
        return Map.of("fixTarget", targetMap(pinned), "fixRequest", Map.copyOf(binding));
    }

    private RestResponses.Pull pullValidated(final TaskDocument draft) {
        validateTask(draft);
        return pull(draft);
    }

    private Target pin(final TaskDocument draft, final RestResponses.Pull pr) {
        if (draft.recovery() != null && draft.recovery().containsKey("fixTarget")) {
            final var pinned = target(TaskStore.map(draft.recovery().get("fixTarget")));
            verify(draft, pinned, true, pr);
            return pinned;
        }
        final var head = pr.head();
        final var headRepo = head.repo();
        final var baseRepo = pr.base().repo();
        final var target = new Target(
                required(headRepo.node_id()),
                repository(required(headRepo.full_name())),
                branch(required(head.ref())),
                sha(head.sha()),
                required(baseRepo.node_id()),
                draft.repository(),
                draft.number(),
                required(pr.node_id()),
                required(pr.html_url()));
        verify(draft, target, true, pr);
        return target;
    }

    /** Reads durable authority only. Legacy ordinary fixes have no upstream discovery grant. */
    public static RequestBinding binding(final TaskDocument task) {
        if (task.recovery() == null || !task.recovery().containsKey("fixRequest")) {
            return null;
        }
        final var map = TaskStore.map(task.recovery().get("fixRequest"));
        final var pinned = target(map);
        final var requesterId = requester(task.actorId());
        final var ref = map.get("upstreamRef");
        if (task.kind() != TaskKind.fix
                || !pinned.upstream().equals(task.repository())
                || !Objects.equals(pinned.number(), task.number())
                || !requesterId.equals(map.get("requesterId"))
                || !targetMap(pinned).equals(task.recovery().get("fixTarget"))
                || !(ref instanceof String value)
                || !value.startsWith("refs/heads/")
                || !fullBranchRef(value.substring("refs/heads/".length())).equals(value)) {
            throw new IllegalStateException("Invalid durable fix request binding");
        }
        return new RequestBinding(
                requesterId,
                pinned.pullRequestId(),
                pinned.number(),
                pinned.url(),
                pinned.repositoryId(),
                pinned.repository(),
                fullBranchRef(pinned.branch()),
                pinned.headSha(),
                pinned.upstreamId(),
                pinned.upstream(),
                value);
    }

    public static String fullBranchRef(final String name) {
        required(name);
        if (name.length() > 255
                || name.equals("@")
                || name.endsWith(".")
                || name.contains("..")
                || name.contains("@{")
                || name.codePoints().anyMatch(c -> Character.isISOControl(c) || " ~^:?*[\\".indexOf(c) >= 0)) {
            throw new IllegalArgumentException("Invalid upstream branch name");
        }
        for (final var part : name.split("/", -1)) {
            if (part.isEmpty() || part.startsWith(".") || part.endsWith(".lock")) {
                throw new IllegalArgumentException("Invalid upstream branch name");
            }
        }
        return "refs/heads/" + name;
    }

    private static String requester(final String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,29}")) {
            throw new IllegalArgumentException("Missing immutable fix requester identity");
        }
        return value;
    }

    public record RequestBinding(
            String requesterId,
            String pullRequestId,
            long number,
            String url,
            String headRepositoryId,
            String headRepository,
            String headRef,
            String headSha,
            String upstreamRepositoryId,
            String upstreamRepository,
            String upstreamRef) {
        /** Checks the read grant against current PR identities and exact pinned head, not its target tip. */
        public void verifyPull(final RestResponses.Pull pull) {
            verifyPull(pull, true);
        }

        private void verifyPull(final RestResponses.Pull pull, final boolean exactHead) {
            if (!"open".equals(pull.state())
                    || Boolean.TRUE.equals(pull.merged())
                    || !(pull.number() instanceof Number n)
                    || new BigDecimal(n.toString()).compareTo(BigDecimal.valueOf(number)) != 0
                    || !pullRequestId.equals(pull.node_id())
                    || !url.equals(pull.html_url())
                    || pull.head() == null
                    || pull.head().repo() == null
                    || pull.base() == null
                    || pull.base().repo() == null
                    || !headRepositoryId.equals(pull.head().repo().node_id())
                    || !headRepository.equals(pull.head().repo().full_name())
                    || !headRef.equals(fullBranchRef(pull.head().ref()))
                    || (exactHead && !headSha.equals(pull.head().sha()))
                    || !upstreamRepositoryId.equals(pull.base().repo().node_id())
                    || !upstreamRepository.equals(pull.base().repo().full_name())
                    || !upstreamRef.equals(fullBranchRef(pull.base().ref()))) {
                throw new StaleBinding("PR no longer matches pinned fix request");
            }
        }
    }

    void validateTask(final TaskDocument task) {
        if (task == null) {
            throw new IllegalArgumentException("Missing fix task");
        }
        if (task.kind() != TaskKind.fix
                || "discussion".equals(task.sourceType())
                || task.discussionId() != null
                || task.number() == null
                || task.number() <= 0) {
            throw new IllegalArgumentException("Fix requires a pull request task, never a discussion");
        }
        repository(task.repository());
        if (!configuration.enabled()) {
            throw new IllegalStateException("Fix publication is disabled");
        }
    }

    void policy(final String repository) {
        if (!configuration.enabled()
                || configuration.repositories() == null
                || !List.of(configuration.repositories().split(",", -1)).stream()
                        .map(String::strip)
                        .anyMatch(repository::equals)) {
            throw new IllegalStateException("Head repository is not explicitly allowed for fixes");
        }
    }

    private RestResponses.Pull pull(final TaskDocument task) {
        final var pr = github.get("/repos/" + task.repository() + "/pulls/" + task.number(), RestResponses.Pull.class);
        if (!"open".equals(pr.state())
                || Boolean.TRUE.equals(pr.merged())
                || !(pr.number() instanceof Number number)
                || new BigDecimal(number.toString()).compareTo(BigDecimal.valueOf(task.number())) != 0) {
            throw new StaleBinding("Fix requires the existing open pull request");
        }
        return pr;
    }

    String verify(final TaskDocument task, final Target target, final boolean exactHead) {
        policy(target.repository());
        return verify(task, target, exactHead, pull(task));
    }

    private String verify(
            final TaskDocument task, final Target target, final boolean exactHead, final RestResponses.Pull pr) {
        final var binding = binding(task);
        if (binding != null) {
            binding.verifyPull(pr, exactHead);
        }
        if (!target.upstream().equals(task.repository())
                || target.number() != task.number()
                || !target.url().equals("https://github.com/" + task.repository() + "/pull/" + task.number())) {
            throw new StaleBinding("Pinned upstream identity changed");
        }
        policy(target.repository());
        final var head = pr.head();
        final var headRepo = head.repo();
        final var baseRepo = pr.base().repo();
        if (!target.pullRequestId().equals(pr.node_id())
                || !target.url().equals(pr.html_url())
                || headRepo == null
                || baseRepo == null
                || !target.repositoryId().equals(headRepo.node_id())
                || !target.repository().equals(headRepo.full_name())
                || !target.upstreamId().equals(baseRepo.node_id())
                || !target.upstream().equals(baseRepo.full_name())
                || !target.branch().equals(head.ref())) {
            throw new StaleBinding("PR no longer matches pinned fix binding");
        }
        final var repo = github.get(prefix(target), RestResponses.Repository.class);
        if (!target.repositoryId().equals(repo.node_id())
                || !target.repository().equals(repo.full_name())
                || !Boolean.FALSE.equals(repo.archived())
                || !Boolean.FALSE.equals(repo.disabled())
                || repo.permissions() == null
                || !Boolean.TRUE.equals(repo.permissions().push())) {
            throw new IllegalStateException("Fix head repository is unavailable or lacks push permission");
        }
        final var upstream = github.get("/repos/" + target.upstream(), RestResponses.Repository.class);
        if (!target.upstreamId().equals(upstream.node_id())
                || !target.upstream().equals(upstream.full_name())
                || !Boolean.FALSE.equals(upstream.archived())
                || !Boolean.FALSE.equals(upstream.disabled())) {
            throw new IllegalStateException("Pinned upstream repository is unavailable");
        }
        final var ref =
                github.get(prefix(target) + "/git/ref/heads/" + encode(target.branch()), RestResponses.Ref.class);
        final var headSha = sha(ref.object().sha());
        if (exactHead && !target.headSha().equals(headSha)) {
            throw new StaleBinding("PR head moved; fix will not rebase or overwrite it");
        }
        if (!Objects.equals(ref.ref(), "refs/heads/" + target.branch()) || !headSha.equals(sha(head.sha()))) {
            throw new IllegalStateException("PR head moved; fix will not rebase or overwrite it");
        }
        return headSha;
    }

    private static String encode(final String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String required(final String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing fix binding field");
        }
        return value;
    }
}
