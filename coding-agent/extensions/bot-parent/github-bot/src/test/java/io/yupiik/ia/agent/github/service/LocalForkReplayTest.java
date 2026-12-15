/*
 * Copyright (c) 2025 - present - Yupiik SAS - https://www.yupiik.com
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.github.service;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.yupiik.fusion.json.JsonMapper;
import io.yupiik.ia.agent.github.client.GitHubClient;
import io.yupiik.ia.agent.github.configuration.ContextConfiguration;
import io.yupiik.ia.agent.github.configuration.FixConfiguration;
import io.yupiik.ia.agent.github.configuration.WorkerOptions;
import io.yupiik.ia.agent.github.context.BrokerAttempt;
import io.yupiik.ia.agent.github.context.ContextHttpServer;
import io.yupiik.ia.agent.github.context.UpstreamSnapshot;
import io.yupiik.ia.agent.github.model.AgentResult;
import io.yupiik.ia.agent.github.model.TaskState;
import io.yupiik.ia.agent.github.store.TaskStore;
import io.yupiik.ia.agent.github.support.BotJsonMapper;
import io.yupiik.ia.agent.github.support.BotTestConfiguration;
import io.yupiik.ia.agent.github.support.TaskFixtures;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalForkReplayTest {
    private static final String RELEASE = "refs/heads/release/2.x";
    private static final String TOPIC = "refs/heads/topic";
    private static final String URL = "https://github.com/up/repo/pull/42";

    @TempDir
    Path home;

    @Test
    void resolvesRealPomConflictAndPublishesOntoReleaseNotDefaultBranch() throws Exception {
        final var upstream = Files.createDirectory(home.resolve("upstream"));
        final var fork = home.resolve("fork");
        final var agent = home.resolve("agent");
        git(upstream, "init", "--object-format=sha1", "-b", "main");
        Files.writeString(upstream.resolve("pom.xml"), pom("2.0", "false"));
        git(upstream, "add", "pom.xml");
        git(upstream, "commit", "-m", "Common ancestor");
        final var ancestor = git(upstream, "rev-parse", "HEAD");
        git(upstream, "branch", "release/2.x");
        Files.writeString(upstream.resolve("pom.xml"), pom("3.0", "false"));
        git(upstream, "commit", "-am", "Start main development");
        final var main = git(upstream, "rev-parse", "HEAD");
        git(upstream, "switch", "release/2.x");
        Files.writeString(upstream.resolve("pom.xml"), pom("2.1", "false"));
        Files.writeString(upstream.resolve("release-notes.txt"), "Release 2.1\n");
        git(upstream, "add", ".");
        git(upstream, "commit", "-m", "Prepare release 2.1");
        final var target = git(upstream, "rev-parse", "HEAD");
        git(upstream, "switch", "main");

        git(home, "clone", "--bare", upstream.toString(), fork.toString());
        git(home, "clone", "--no-local", "--single-branch", fork.toString(), agent.toString());
        git(agent, "switch", "-c", "topic", ancestor);
        Files.writeString(agent.resolve("pom.xml"), pom("2.0", "true"));
        git(agent, "commit", "-am", "Enable feature");
        final var first = git(agent, "rev-parse", "HEAD");
        Files.writeString(agent.resolve("feature.txt"), "Feature documentation\n");
        git(agent, "add", "feature.txt");
        git(agent, "commit", "-m", "Document feature");
        final var original = git(agent, "rev-parse", "HEAD");
        git(agent, "push", "origin", TOPIC);
        git(agent, "checkout", "--detach", original);
        git(agent, "remote", "remove", "origin");
        assertEquals("", git(agent, "status", "--porcelain"));
        assertEquals(original, git(agent, "rev-parse", "HEAD"));
        assertTrue(Files.notExists(agent.resolve(".git/rebase-merge")));
        assertTrue(Files.notExists(agent.resolve(".git/rebase-apply")));

        assertNotEquals(main, target);
        final var resolved = pom("2.1", "true");
        final List<String> replayed;

        try (final var json = BotJsonMapper.create(ignored -> Optional.empty())) {
            final var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> serve(exchange, json, upstream, fork));
            server.start();
            try (final var github = new GitHubClient(
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    json,
                    () -> "fixture-token",
                    BotTestConfiguration.CLOCK)) {
                final var config = new FixConfiguration(true, "fork/repo", true, "fork/repo:" + TOPIC);
                final var store = new TaskStore(BotTestConfiguration.home(home.resolve("tasks")), json);
                final var id = store.transaction(state -> {
                    final var queued = state.enqueue(
                            "mention",
                            TaskFixtures.task(Map.of(
                                    "repository",
                                    "up/repo",
                                    "number",
                                    42,
                                    "kind",
                                    "fix",
                                    "request",
                                    "resolve the conflict")));
                    final var task = state.task(queued);
                    task.actorId("123");
                    task.attempts(1);
                    task.runtimeId("yca-" + queued + "-1");
                    task.state(TaskState.running);
                    return queued;
                });
                final var task = store.transaction(state -> state.task(id).document());
                final var recovery = new FixRequestAuthority(github, config).pinBindings(task);
                final var bound = store.transaction(state -> {
                    state.task(id).recovery(recovery);
                    return state.task(id).document();
                });
                final var context = new ContextConfiguration(
                        "127.0.0.1",
                        0,
                        "https://localhost",
                        "",
                        upstreamTransport(upstream).toString(),
                        "",
                        64,
                        8 * 1024 * 1024,
                        8 * 1024 * 1024);
                final String snapshotId;
                final var depth = 8;
                try (final var broker = new BrokerAttempt(
                                context,
                                new WorkerOptions.Source(WorkerOptions.SourceMode.git, "", depth, 8 * 1024 * 1024, 15),
                                github,
                                json,
                                bound,
                                home,
                                agent,
                                agent,
                                BotTestConfiguration.CLOCK,
                                Duration.ofMinutes(1),
                                store);
                        final var client = HttpClient.newBuilder()
                                .version(HttpClient.Version.HTTP_1_1)
                                .build()) {
                    // This replay uses the private loopback listener. AgentBrokerHttpsTest covers the TLS/helper
                    // boundary.
                    final var endpoint = URI.create(broker.privateEndpoint());
                    final var branches = rpc(client, json, broker, Map.of("operation", "list_upstream_branches"));
                    assertEquals(
                            List.of(
                                    Map.of("branch", "main", "ref", "refs/heads/main"),
                                    Map.of("branch", "release/2.x", "ref", RELEASE)),
                            branches.get("entries"));
                    final var summary = rpc(client, json, broker, Map.of("operation", "summary"));
                    final var targetRef =
                            (String) TaskStore.map(summary.get("fixRequest")).get("upstreamRef");
                    assertEquals(RELEASE, targetRef);
                    final var snapshot = rpc(
                            client,
                            json,
                            broker,
                            Map.of(
                                    "operation",
                                    "resolve_upstream",
                                    "branch",
                                    targetRef.substring("refs/heads/".length())));
                    snapshotId = (String) snapshot.get("snapshotId");
                    assertEquals(RELEASE, snapshot.get("ref"));
                    assertEquals(target, snapshot.get("sha"));
                    assertThrows(
                            IllegalArgumentException.class,
                            () -> UpstreamSnapshot.require(
                                    store.transaction(state -> state.task(id).document()), snapshotId));

                    final var source = prepareUpstream(client, json, broker, snapshotId, depth);
                    assertEquals(snapshotId, source.get("snapshotId"));
                    assertEquals(target, source.get("headSha"));
                    assertEquals("git/" + source.get("generation") + ".git", source.get("gitPath"));
                    final var localRef = "refs/remotes/broker/upstream/" + snapshotId;
                    final var gitUrl = endpoint.resolve((String) source.get("gitPath"));
                    fetchUpstream(agent, broker, gitUrl, (String) source.get("headSha"), localRef, depth);
                    assertEquals(target, git(agent, "rev-parse", localRef));
                    assertEquals(original, git(agent, "rev-parse", "HEAD"));
                    assertEquals("", git(agent, "status", "--porcelain"));
                    assertEquals("", git(agent, "remote"));
                    assertEquals(ancestor, git(agent, "merge-base", original, localRef));
                    replayed = replay(agent, localRef, first, resolved);
                }

                final var staged = store.transaction(state -> state.task(id).document());
                assertEquals(
                        new UpstreamSnapshot(snapshotId, "UP_ID", "up/repo", RELEASE, target),
                        UpstreamSnapshot.require(staged, snapshotId));
                final var commits = List.of(
                        replayCommit(agent, first, replayed.get(0), "pom.xml"),
                        replayCommit(agent, original, replayed.get(1), "feature.txt"));
                final var result = TaskFixtures.result(Map.of(
                        "taskId",
                        id,
                        "replay",
                        new AgentResult.Replay(
                                1,
                                original,
                                snapshotId,
                                commits,
                                List.of(new AgentResult.ReviewCheck(
                                        "Clean checkout",
                                        "git status --porcelain",
                                        ".",
                                        "passed",
                                        "No pending changes after rebase",
                                        null)))));
                assertEquals(URL, new FixPublisher(github, store, json, config).publish(staged, result, () -> true));
            } finally {
                server.stop(0);
            }
        }
        final var published = git(fork, "rev-list", "--reverse", target + ".." + TOPIC)
                .lines()
                .toList();
        assertEquals(2, published.size());
        assertEquals(target, git(fork, "rev-parse", published.get(0) + "^"));
        assertEquals(published.get(0), git(fork, "rev-parse", published.get(1) + "^"));
        for (int i = 0; i < published.size(); i++) {
            assertEquals(
                    git(agent, "rev-parse", replayed.get(i) + "^{tree}"),
                    git(fork, "rev-parse", published.get(i) + "^{tree}"));
        }
        assertEquals(resolved.stripTrailing(), git(fork, "show", TOPIC + ":pom.xml"));
        assertEquals("Release 2.1", git(fork, "show", TOPIC + ":release-notes.txt"));
        assertEquals("Feature documentation", git(fork, "show", TOPIC + ":feature.txt"));
        assertEquals(target, git(fork, "merge-base", RELEASE, TOPIC)); // Fast-forward mergeable into the actual target.
        assertEquals(main, git(upstream, "rev-parse", "refs/heads/main"));
        assertEquals(target, git(upstream, "rev-parse", RELEASE));
    }

    private Map<String, Object> rpc(
            final HttpClient client, final JsonMapper json, final BrokerAttempt broker, final Map<String, Object> input)
            throws Exception {
        final var response = client.send(
                HttpRequest.newBuilder(URI.create(broker.privateEndpoint()))
                        .timeout(Duration.ofSeconds(5))
                        .header("Content-Type", "application/json")
                        .header(
                                "Authorization",
                                "Bearer " + broker.credentials().get(ContextHttpServer.CONTROL_TOKEN_ENV))
                        .POST(HttpRequest.BodyPublishers.ofString(json.toString(input)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response::body);
        final var envelope = TaskStore.map(json.fromString(Object.class, response.body()));
        assertEquals(true, envelope.get("ok"), response::body);
        return TaskStore.map(envelope.get("body"));
    }

    private Map<String, Object> prepareUpstream(
            final HttpClient client,
            final JsonMapper json,
            final BrokerAttempt broker,
            final String snapshotId,
            final int depth)
            throws Exception {
        final var started = rpc(
                client,
                json,
                broker,
                Map.of("operation", "prepare_upstream", "snapshotId", snapshotId, "depth", depth));
        final var poll = Map.<String, Object>of(
                "operation", "operation_status", "operationId", started.get("operationId"), "waitMillis", 1000);
        var status = started;
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while ("pending".equals(status.get("status")) && System.nanoTime() < deadline) {
            status = rpc(client, json, broker, poll);
        }
        assertEquals("complete", status.get("status"), status.toString());
        return TaskStore.map(status.get("source"));
    }

    private Path upstreamTransport(final Path upstream) throws IOException {
        // As in the HTTPS fixture, substitute only the exact GitHub URL at the host transport boundary.
        final var launcher = home.resolve("upstream-git");
        Files.writeString(
                launcher, """
                #!/bin/sh
                for argument do
                    shift
                    case "$argument" in
                        https://github.com/up/repo.git) argument='%s' ;;
                    esac
                    set -- "$@" "$argument"
                done
                GIT_ALLOW_PROTOCOL=file exec git "$@"
                """.formatted(upstream.toUri().toASCIIString().replace("'", "'\"'\"'")));
        Files.setPosixFilePermissions(launcher, PosixFilePermissions.fromString("rwx------"));
        return launcher;
    }

    private void fetchUpstream(
            final Path agent,
            final BrokerAttempt broker,
            final URI gitUrl,
            final String sha,
            final String localRef,
            final int depth)
            throws Exception {
        final var token = broker.credentials().get(ContextHttpServer.GIT_TOKEN_ENV);
        final var auth = Base64.getEncoder().encodeToString(("context:" + token).getBytes(UTF_8));
        runGit(agent, 1, new byte[0], "cat-file", "-e", sha);
        gitOutput(
                agent,
                0,
                new byte[0],
                Map.of("GIT_ALLOW_PROTOCOL", "http", "REPLAY_GIT_AUTH", "Authorization: Basic " + auth),
                "--config-env=http.extraHeader=REPLAY_GIT_AUTH",
                "-c",
                "http.followRedirects=false",
                "-c",
                "http.proxy=",
                "fetch",
                "--atomic",
                "--update-shallow",
                "--no-tags",
                "--no-write-fetch-head",
                "--depth=" + depth,
                gitUrl.toASCIIString(),
                sha + ":" + localRef);
    }

    private List<String> replay(final Path agent, final String localRef, final String first, final String resolved)
            throws Exception {
        runGit(agent, 1, new byte[0], "rebase", localRef);
        assertEquals("UU pom.xml", git(agent, "status", "--porcelain"));
        assertEquals(first, git(agent, "rev-parse", "REBASE_HEAD"));
        Files.writeString(agent.resolve("pom.xml"), resolved);
        git(agent, "add", "pom.xml");
        git(agent, "rebase", "--continue");
        assertEquals("", git(agent, "status", "--porcelain"));
        final var replayed =
                git(agent, "rev-list", "--reverse", localRef + "..HEAD").lines().toList();
        assertEquals(2, replayed.size());
        return replayed;
    }

    private AgentResult.ReplayCommit replayCommit(
            final Path agent, final String original, final String replayed, final String path) throws Exception {
        final var content = gitOutput(agent, 0, new byte[0], "show", replayed + ":" + path);
        return new AgentResult.ReplayCommit(
                original,
                git(agent, "show", "-s", "--format=%s", replayed),
                git(agent, "rev-parse", replayed + "^{tree}"),
                List.of(new AgentResult.Change(path, Base64.getEncoder().encodeToString(content), false, null)));
    }

    private void serve(final HttpExchange exchange, final JsonMapper json, final Path upstream, final Path fork)
            throws IOException {
        try (exchange) {
            int status = 200;
            Object response;
            try {
                final var path = exchange.getRequestURI().getPath();
                final var repo = path.startsWith("/repos/up/") ? upstream : fork;
                response = switch (exchange.getRequestMethod()) {
                    case "GET" -> read(path, repo, fork);
                    case "POST" ->
                        write(
                                path,
                                TaskStore.map(json.fromString(
                                        Object.class,
                                        new String(exchange.getRequestBody().readAllBytes(), UTF_8))),
                                fork);
                    default -> throw new IllegalArgumentException(exchange.getRequestMethod());
                };
            } catch (final Exception | AssertionError failure) {
                status = 400;
                response = Map.of("message", failure.toString());
            }
            final var bytes = json.toString(response).getBytes(UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private Object read(final String path, final Path repo, final Path fork) throws Exception {
        return switch (path) {
            case "/repos/up/repo/pulls/42" ->
                Map.of(
                        "number",
                        42,
                        "node_id",
                        "PR_ID",
                        "state",
                        "open",
                        "html_url",
                        URL,
                        "head",
                        Map.of("ref", "topic", "sha", git(fork, "rev-parse", TOPIC), "repo", repository(false)),
                        "base",
                        Map.of("ref", "release/2.x", "repo", repository(true), "sha", git(repo, "rev-parse", RELEASE)));
            case "/repos/up/repo", "/repos/fork/repo" -> repository(!repo.equals(fork));
            case "/repos/up/repo/branches" ->
                git(repo, "for-each-ref", "--format=%(refname:short)", "refs/heads/")
                        .lines()
                        .map(branch -> Map.of("name", branch))
                        .toList();
            case "/repos/up/repo/git/ref/heads/release/2.x" -> ref(repo, RELEASE);
            case "/repos/fork/repo/git/ref/heads/topic" -> ref(repo, TOPIC);
            default -> {
                final var object = path.substring(path.lastIndexOf('/') + 1);
                if (path.contains("/git/commits/")) {
                    final var objects = git(repo, "rev-list", "--parents", "-n", "1", object)
                            .split(" ");
                    yield Map.of(
                            "sha",
                            objects[0],
                            "tree",
                            oid(git(repo, "rev-parse", object + "^{tree}")),
                            "parents",
                            Arrays.stream(objects).skip(1).map(this::oid).toList());
                }
                if (path.contains("/git/trees/")) {
                    final var tree = git(repo, "ls-tree", object)
                            .lines()
                            .map(line -> {
                                final var fields = line.split("[ \t]", 4);
                                return Map.of(
                                        "mode", fields[0], "type", fields[1], "sha", fields[2], "path", fields[3]);
                            })
                            .toList();
                    yield Map.of("sha", object, "truncated", false, "tree", tree);
                }
                if (path.contains("/compare/")) {
                    final var range = object.split("\\.\\.\\.");
                    final var base = git(repo, "merge-base", range[0], range[1]);
                    assertNotEquals(range[0], base);
                    assertNotEquals(range[1], base);
                    yield Map.of("status", "diverged", "base_commit", oid(range[0]), "merge_base_commit", oid(base));
                }
                throw new IllegalArgumentException(path);
            }
        };
    }

    private Object write(final String path, final Map<String, Object> body, final Path fork) throws Exception {
        return switch (path) {
            case "/repos/fork/repo/git/blobs" -> {
                assertEquals("base64", body.get("encoding"));
                yield oid(runGit(
                        fork,
                        0,
                        Base64.getDecoder().decode((String) body.get("content")),
                        "hash-object",
                        "-w",
                        "--stdin"));
            }
            case "/repos/fork/repo/git/trees" -> {
                final var entries = new LinkedHashMap<String, String>();
                for (final var line : git(fork, "ls-tree", (String) body.get("base_tree"))
                        .lines()
                        .toList()) {
                    entries.put(line.substring(line.indexOf('\t') + 1), line);
                }
                for (final var raw : (List<?>) body.get("tree")) {
                    final var entry = TaskStore.map(raw);
                    final var name = (String) entry.get("path");
                    entries.put(
                            name, entry.get("mode") + " " + entry.get("type") + " " + entry.get("sha") + "\t" + name);
                }
                yield oid(runGit(fork, 0, (String.join("\n", entries.values()) + "\n").getBytes(UTF_8), "mktree"));
            }
            case "/repos/fork/repo/git/commits" -> {
                final var parents = (List<?>) body.get("parents");
                assertEquals(1, parents.size());
                yield oid(git(
                        fork,
                        "commit-tree",
                        (String) body.get("tree"),
                        "-p",
                        (String) parents.getFirst(),
                        "-m",
                        (String) body.get("message")));
            }
            case "/graphql" -> {
                final var input =
                        TaskStore.map(TaskStore.map(body.get("variables")).get("input"));
                final var updates = (List<?>) input.get("refUpdates");
                final var update = TaskStore.map(updates.getFirst());
                assertEquals(1, updates.size());
                assertEquals("HEAD_ID", input.get("repositoryId"));
                assertEquals(TOPIC, update.get("name"));
                assertEquals(true, update.get("force"));
                git(fork, "update-ref", TOPIC, (String) update.get("afterOid"), (String) update.get("beforeOid"));
                yield Map.of("data", Map.of("updateRefs", Map.of("clientMutationId", input.get("clientMutationId"))));
            }
            default -> throw new IllegalArgumentException(path);
        };
    }

    private Map<String, Object> repository(final boolean upstream) {
        return Map.of(
                "id",
                upstream ? 101 : 102,
                "node_id",
                upstream ? "UP_ID" : "HEAD_ID",
                "full_name",
                upstream ? "up/repo" : "fork/repo",
                "default_branch",
                "main",
                "archived",
                false,
                "disabled",
                false,
                "permissions",
                Map.of("push", !upstream));
    }

    private Map<String, Object> ref(final Path repo, final String name) throws Exception {
        return Map.of("ref", name, "object", oid(git(repo, "rev-parse", name)));
    }

    private Map<String, String> oid(final String sha) {
        return Map.of("sha", sha);
    }

    private String git(final Path repo, final String... args) throws Exception {
        return runGit(repo, 0, new byte[0], args);
    }

    private String runGit(final Path repo, final int expectedExit, final byte[] input, final String... args)
            throws Exception {
        return new String(gitOutput(repo, expectedExit, input, args), UTF_8).stripTrailing();
    }

    private byte[] gitOutput(final Path repo, final int expectedExit, final byte[] input, final String... args)
            throws Exception {
        return gitOutput(repo, expectedExit, input, Map.of(), args);
    }

    private byte[] gitOutput(
            final Path repo,
            final int expectedExit,
            final byte[] input,
            final Map<String, String> environment,
            final String... args)
            throws Exception {
        final var command = new ArrayList<>(List.of(
                "git",
                "-C",
                repo.toString(),
                "-c",
                "user.name=Replay Fixture",
                "-c",
                "user.email=replay@example.invalid"));
        command.addAll(List.of(args));
        final var builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().keySet().removeIf(key -> key.startsWith("GIT_"));
        builder.environment()
                .putAll(Map.of(
                        "GIT_CONFIG_NOSYSTEM",
                        "1",
                        "GIT_CONFIG_GLOBAL",
                        "/dev/null",
                        "GIT_ALLOW_PROTOCOL",
                        "file",
                        "GIT_EDITOR",
                        "true",
                        "LC_ALL",
                        "C"));
        builder.environment().putAll(environment);
        final var process = builder.start();
        try {
            try (final var stdin = process.getOutputStream()) {
                stdin.write(input);
            }
            // Fixture commands produce only small output, below pipe capacity.
            assertTrue(process.waitFor(15, TimeUnit.SECONDS), command.toString());
            final var output = process.getInputStream().readAllBytes();
            assertEquals(expectedExit, process.exitValue(), () -> command + "\n" + new String(output, UTF_8));
            return output;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private String pom(final String version, final String enabled) {
        return """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>fixture</groupId>
                  <artifactId>fork-replay</artifactId>
                  <version>%s</version><properties><feature.enabled>%s</feature.enabled></properties>
                </project>
                """.formatted(version, enabled);
    }
}
