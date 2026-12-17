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
package io.yupiik.ia.agent.github.context;

import static io.yupiik.ia.agent.github.context.ContextTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.yupiik.fusion.framework.api.configuration.Configuration;
import io.yupiik.ia.agent.core.io.Stdout;
import io.yupiik.ia.agent.github.configuration.WorkerOptions;
import io.yupiik.ia.agent.github.context.agent.AgentBrokerSource;
import io.yupiik.ia.agent.github.store.MutableTask;
import io.yupiik.ia.agent.github.support.OwnedTestProcess;
import io.yupiik.ia.agent.github.support.TaskFixtures;
import io.yupiik.ia.agent.github.support.TestJava;
import io.yupiik.ia.agent.gitproxy.TrustedGitStore;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;

/** Real TLS and Git boundary test; no fake Git, permissive trust manager or TLS-verification bypass. */
class AgentBrokerHttpsTest {
    private static final Pattern FETCH_FAILURE = Pattern.compile(
            "Broker source operation failed: stage=git_fetch code=GIT_EXIT processors=[0-9]+ commonPoolParallelism=[0-9]+\\n");
    private static final Pattern VALIDATION_FAILURE = Pattern.compile(
            "Broker source operation failed: stage=validation code=REJECTED processors=[0-9]+ commonPoolParallelism=[0-9]+\\n");
    private static final String STORE_PASSWORD = "changeit";

    @TempDir
    private static Path shared;

    private static TlsTestSupport.Material material;
    private static ContextTestSupport.GitFixture repository;

    @BeforeAll
    static void immutableFixtures() throws Exception {
        material = TlsTestSupport.create(shared.resolve("tls"), STORE_PASSWORD);
        repository = ContextTestSupport.sourceFixture(shared.resolve("upstream with 'quotes'"));
    }

    @AfterAll
    static void releaseFixtures() {
        material = null;
        repository = null;
    }

    @Test
    void exportedCertificateMatchesKeyStore() throws Exception {
        final var keys = KeyStore.getInstance("PKCS12");
        try (final var input = Files.newInputStream(material.store())) {
            keys.load(input, STORE_PASSWORD.toCharArray());
        }
        assertTrue(keys.isKeyEntry("localhost"));
        try (final var input = Files.newInputStream(material.certificate())) {
            final var certificate = CertificateFactory.getInstance("X.509").generateCertificate(input);
            assertArrayEquals(keys.getCertificate("localhost").getEncoded(), certificate.getEncoded());
            certificate.verify(certificate.getPublicKey());
        }
    }

    // Failed operation/cleanup logs must also survive JUnit's directory cleanup.
    @TempDir(cleanup = CleanupMode.ON_SUCCESS)
    Path temporary;

    private int diagnosticHelper;
    private long diagnosticMethodStart;

    // Aggregate integration budget for the sequential helpers plus fixture/cleanup.
    // Not a production latency claim; each helper retains --timeout 20 and its 30-second parent wait.
    @Test
    @Timeout(value = 8, unit = TimeUnit.MINUTES)
    void independentHelperPreservesAgentWorkAcrossVerifiedHttpsSourceOperations() throws Exception {
        diagnosticMethodStart = System.nanoTime();
        System.out.println("HTTPS_METHOD_BEGIN wall=" + Instant.now() + " nano=" + diagnosticMethodStart);
        final var profile = "1".equals(System.getenv("PROFILE_BROKER_HTTPS"));
        final var timings = temporary.resolve("git-timing.log");
        final var clientGit = profile ? timedGit("client", Path.of(GIT), timings) : null;
        final var brokerGit = profile ? timedGit("broker", repository.executable(), timings) : repository.executable();
        final var store = material.store();
        final var certificate = material.certificate();
        final var keys = KeyStore.getInstance("PKCS12");
        try (final var input = Files.newInputStream(store)) {
            keys.load(input, STORE_PASSWORD.toCharArray());
        }
        final var managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys, STORE_PASSWORD.toCharArray());
        final var tls = SSLContext.getInstance("TLS");
        tls.init(managers.getKeyManagers(), null, null);
        final var proxy = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        proxy.setHttpsConfigurator(new HttpsConfigurator(tls));
        final var requests = new CopyOnWriteArrayList<String>();
        try (final var executor = Executors.newVirtualThreadPerTaskExecutor();
                final var fixture = new ContextTestSupport(temporary.resolve("upstream"));
                final var forward = HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .build()) {
            final var head = repository.head();
            final var tag =
                    git(repository.directory(), "rev-parse", "refs/tags/v1").strip();
            final var service = boundFix(fixture, head, brokerGit);
            try (final var server = new ContextHttpServer(fixture.configuration(""), service, fixture.json)) {
                proxy.setExecutor(executor);
                proxy.createContext("/", exchange -> {
                    try (exchange) {
                        requests.add(exchange.getRequestURI().toString());
                        final var request = HttpRequest.newBuilder(
                                        URI.create("http://127.0.0.1:" + server.port() + exchange.getRequestURI()))
                                .timeout(Duration.ofSeconds(15));
                        exchange.getRequestHeaders().forEach((name, values) -> {
                            if (!List.of(
                                            "host",
                                            "connection",
                                            "content-length",
                                            "expect",
                                            "upgrade",
                                            "transfer-encoding")
                                    .contains(name.toLowerCase(Locale.ROOT))) {
                                values.forEach(value -> request.header(name, value));
                            }
                        });
                        request.method(
                                exchange.getRequestMethod(),
                                HttpRequest.BodyPublishers.ofByteArray(
                                        exchange.getRequestBody().readAllBytes()));
                        final HttpResponse<byte[]> response;
                        final var started = System.nanoTime();
                        try {
                            response = forward.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
                        } catch (final InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IOException(interrupted);
                        }
                        if (profile) {
                            final var kind = exchange.getRequestURI().getPath().equals(server.route() + "/rpc")
                                    ? "rpc"
                                    : "git-http";
                            System.out.println("HTTPS_PROFILE kind=" + kind + " end=" + Instant.now() + " elapsedNanos="
                                    + (System.nanoTime() - started));
                        }
                        response.headers().map().forEach((name, values) -> {
                            if (!List.of("content-length", "connection", "transfer-encoding")
                                    .contains(name.toLowerCase(Locale.ROOT))) {
                                exchange.getResponseHeaders().put(name, values);
                            }
                        });
                        exchange.sendResponseHeaders(response.statusCode(), response.body().length);
                        exchange.getResponseBody().write(response.body());
                    }
                });
                proxy.start();
                final var endpoint = "https://localhost:" + proxy.getAddress().getPort() + server.route() + "/rpc";
                final var workspace = Files.createDirectory(temporary.resolve("agent with 'quotes'"));
                final var environment = Map.of(
                        ContextHttpServer.CONTROL_TOKEN_ENV,
                        server.credentials().get(ContextHttpServer.CONTROL_TOKEN_ENV),
                        ContextHttpServer.GIT_TOKEN_ENV,
                        server.credentials().get(ContextHttpServer.GIT_TOKEN_ENV),
                        "GH_TOKEN",
                        "must-not-leak-upstream-token");
                final var flags = new ArrayList<>(List.of(
                        "--endpoint",
                        endpoint,
                        "--repository",
                        "acme/primary",
                        "--head",
                        head,
                        "--max-depth",
                        "8",
                        "--max-bytes",
                        "8388608",
                        "--timeout",
                        "20"));
                if (clientGit != null) {
                    flags.addAll(List.of("--git", clientGit.toString()));
                }
                final var withoutNativeCa = List.copyOf(flags);
                flags.addAll(List.of("--ca-file", certificate.toString()));
                final var untrusted = run(
                        Files.createDirectory(temporary.resolve("untrusted")),
                        helper(store, withoutNativeCa, "init", "src"),
                        environment,
                        "");
                assertNotEquals(0, untrusted.exit());
                assertTrue(FETCH_FAILURE.matcher(untrusted.output()).matches(), untrusted.output());
                assertTrue(
                        requests.stream().noneMatch(path -> path.contains("/git/")),
                        "Untrusted native TLS must not reach Git HTTP");
                assertEquals(
                        List.of(
                                "/repos/acme/primary",
                                "/repos/acme/primary",
                                "/repos/acme/primary",
                                "/repos/acme/primary"),
                        fixture.requests);
                fixture.requests.clear();
                requests.clear();
                final var initialized = run(workspace, helper(store, flags, "init", "src"), environment, "");
                assertEquals(0, initialized.exit(), initialized.output());
                assertEquals(List.of("/repos/acme/primary", "/repos/acme/primary"), fixture.requests);
                assertTrue(requests.stream().anyMatch(path -> path.equals(server.route() + "/rpc")));
                assertTrue(requests.stream().anyMatch(path -> path.contains("/git/")));

                final var repo = workspace.resolve("repository");
                assertEquals(
                        List.of(head, "true"),
                        git(repo, "rev-parse", "HEAD", "--is-shallow-repository")
                                .lines()
                                .toList());
                assertEquals("1", git(repo, "rev-list", "--count", "HEAD").strip());
                assertEquals("source\n", Files.readString(repo.resolve("src/code.txt")));
                assertFalse(Files.exists(repo.resolve("docs/guide.txt")));
                assertFalse(Files.exists(repo.resolve(".git/objects/info/alternates")));
                assertEquals("", git(repo, "tag", "--list"));
                // The shared history journey: committed and dirty work survive each operation.
                Files.writeString(repo.resolve("src/code.txt"), "committed agent work\n");
                git(repo, "add", "src/code.txt");
                git(
                        repo,
                        "-c",
                        "user.name=Agent",
                        "-c",
                        "user.email=agent@example.invalid",
                        "commit",
                        "-m",
                        "agent work");
                final var localHead = git(repo, "rev-parse", "HEAD").strip();
                Files.writeString(repo.resolve("src/code.txt"), "uncommitted agent work\n");
                Files.writeString(repo.resolve("untracked.txt"), "untracked agent work\n");
                final var history = run(workspace, helper(History.class, store, flags, localHead), environment, "");
                assertEquals(0, history.exit(), history.output());
                assertTrue(history.output().contains("history complete"), history.output());
                assertEquals("3", git(repo, "rev-list", "--count", "HEAD").strip());
                assertEquals(
                        List.of(tag, repository.old(), head),
                        git(repo, "rev-parse", "refs/tags/v1", "v1^{}", "refs/remotes/broker/BASE")
                                .lines()
                                .toList());
                assertTrue(git(repo, "describe", "HEAD").strip().startsWith("v1-2-g"));
                final var deniedExpansion = run(workspace, helper(store, flags, "expand", "docs"), environment, "");
                assertNotEquals(0, deniedExpansion.exit());
                assertFalse(Files.exists(repo.resolve("docs/guide.txt")));
                assertEquals("uncommitted agent work\n", Files.readString(repo.resolve("src/code.txt")));
                git(repo, "add", "src/code.txt", "untracked.txt");
                git(
                        repo,
                        "-c",
                        "user.name=Agent",
                        "-c",
                        "user.email=agent@example.invalid",
                        "commit",
                        "-m",
                        "more agent work");
                final var committedHead = git(repo, "rev-parse", "HEAD").strip();
                Files.createDirectories(repo.resolve("docs"));
                Files.writeString(repo.resolve("docs/guide.txt"), "collision\n");
                assertNotEquals(
                        0,
                        run(workspace, helper(store, flags, "expand", "docs"), environment, "")
                                .exit());
                assertEquals("collision\n", Files.readString(repo.resolve("docs/guide.txt")));
                Files.delete(repo.resolve("docs/guide.txt"));
                final var expanded = run(workspace, helper(store, flags, "expand", "docs"), environment, "");
                assertEquals(0, expanded.exit(), expanded.output());
                assertEquals("guide\n", Files.readString(repo.resolve("docs/guide.txt")));
                assertEquals("uncommitted agent work\n", Files.readString(repo.resolve("src/code.txt")));
                assertEquals(committedHead, git(repo, "rev-parse", "HEAD").strip());
                assertEquals("", git(repo, "status", "--porcelain"));
                final var snapshot =
                        body(service.call(Map.of("operation", "resolve_upstream", "branch", "release/2.x")));
                final var snapshotId = snapshot.get("snapshotId").toString();
                git(repo, "checkout", "--detach", repository.old());
                final var headFile = repo.resolve(".git/HEAD");
                final var detachedHead = Files.readString(headFile);
                assertEquals(repository.old(), detachedHead.strip());
                Files.writeString(repo.resolve("local.txt"), "staged work\n");
                git(repo, "add", "local.txt");
                Files.writeString(repo.resolve("local.txt"), "unstaged work\n");
                final var index = Files.readAllBytes(repo.resolve(".git/index"));
                final var origin = git(repo, "remote", "get-url", "origin").strip();
                final var fetched =
                        run(workspace, helper(store, flags, "fetch-upstream", snapshotId, "2"), environment, "");
                assertEquals(0, fetched.exit(), fetched.output());
                final var localRef = "refs/remotes/broker/upstream/" + snapshotId;
                assertTrue(fetched.output().contains(localRef));
                assertEquals(
                        List.of(repository.old(), repository.old()),
                        git(repo, "rev-parse", localRef, "HEAD").lines().toList());
                assertArrayEquals(index, Files.readAllBytes(repo.resolve(".git/index")));
                assertEquals(detachedHead, Files.readString(headFile));
                assertEquals("unstaged work\n", Files.readString(repo.resolve("local.txt")));
                final var credentialCommand = helper(store, flags, "credential", "get");
                assertOriginAuthenticates(repo, origin, certificate, credentialCommand, environment);

                // Preparation still succeeds with Java's trust store; native Git rejects the TLS
                // certificate after the helper has switched to the temporary generation path.
                final var failed = run(
                        workspace, helper(store, withoutNativeCa, "fetch-upstream", snapshotId, "2"), environment, "");
                assertNotEquals(0, failed.exit());
                assertTrue(FETCH_FAILURE.matcher(failed.output()).matches(), failed.output());
                assertArrayEquals(index, Files.readAllBytes(repo.resolve(".git/index")));
                assertEquals(detachedHead, Files.readString(headFile));
                assertEquals("unstaged work\n", Files.readString(repo.resolve("local.txt")));
                assertEquals(repository.old(), git(repo, "rev-parse", localRef).strip());
                assertOriginAuthenticates(repo, origin, certificate, credentialCommand, environment);

                final var state = new Properties();
                try (final var input = Files.newInputStream(repo.resolve(".git/yca-broker.properties"))) {
                    state.load(input);
                }
                final var gitPath = state.getProperty("gitPath");
                assertEquals(URI.create(origin).getRawPath().substring(1), gitPath);
                final var credential =
                        "protocol=https\nhost=localhost:" + proxy.getAddress().getPort() + "\npath=" + gitPath + "\n\n";
                final var scopeCommand = helper(CredentialScope.class, store, flags, "credential", "get", gitPath);
                final var scope = run(repo, scopeCommand, environment, credential);
                assertEquals(0, scope.exit(), scope.output());
                assertEquals("", scope.output());
                final var denied = run(
                        repo, credentialCommand, environment, credential.replace("protocol=https", "protocol=http"));
                assertNotEquals(0, denied.exit());
                assertTrue(VALIDATION_FAILURE.matcher(denied.output()).matches(), denied.output());
                for (final var file :
                        List.of(repo.resolve(".git/config"), repo.resolve(".git/yca-broker.properties"))) {
                    final var contents = Files.readString(file);
                    for (final var secret : List.of(
                            environment.get(ContextHttpServer.CONTROL_TOKEN_ENV),
                            environment.get(ContextHttpServer.GIT_TOKEN_ENV),
                            environment.get("GH_TOKEN"))) {
                        assertFalse(contents.contains(secret), file.toString());
                        assertFalse(initialized.output().contains(secret));
                        assertFalse(history.output().contains(secret));
                        assertFalse(expanded.output().contains(secret));
                    }
                }
            } finally {
                // Stop accepting exchanges before closing the forwarding client and handler executor.
                proxy.stop(0);
                if (profile && Files.exists(timings)) {
                    System.out.print(Files.readString(timings));
                }
            }
        } finally {
            proxy.stop(0);
            System.out.println("HTTPS_METHOD_END wall=" + Instant.now() + " elapsedNanos="
                    + (System.nanoTime() - diagnosticMethodStart));
        }
    }

    // Keep an isolated working directory and real CLI parsing/container teardown per command.
    // A CLI failure exits this process, so later operations cannot mask an earlier failure.
    public static final class History {
        public static void main(final String... args) throws Exception {
            final var repo = Path.of("repository");
            final var localHead = args[args.length - 1];
            final var flags = List.of(args).subList(0, args.length - 1);
            for (final var operation : List.of(List.of("deepen", "1"), List.of("tags"), List.of("base"))) {
                final var command = new ArrayList<>(flags);
                command.addAll(operation);
                System.out.println("history: " + operation.getFirst());
                AgentBrokerSource.main(command.toArray(String[]::new));
                assertEquals(localHead, git(repo, "rev-parse", "HEAD").strip());
                assertEquals("uncommitted agent work\n", Files.readString(repo.resolve("src/code.txt")));
                assertEquals("untracked agent work\n", Files.readString(repo.resolve("untracked.txt")));
            }
            System.out.println("history complete");
        }
    }

    public static final class CredentialScope {
        public static void main(final String... args) throws Exception {
            final var gitPath = args[args.length - 1];
            final var credential = new String(System.in.readAllBytes(), StandardCharsets.UTF_8);
            final var type = Class.forName(AgentBrokerSource.class.getName() + "$Options");
            final var parse = type.getDeclaredMethod("parse", String[].class);
            parse.setAccessible(true);
            final var operation = List.of(args).subList(0, args.length - 1).toArray(String[]::new);
            final var options = parse.invoke(null, (Object) operation);
            final var handler = AgentBrokerSource.class.getDeclaredMethod(
                    "credential", InputStream.class, type, Configuration.class, Stdout.class);
            handler.setAccessible(true);
            final var configuration = Configuration.of(System.getenv());
            final var response = new ByteArrayOutputStream();
            try (final var output = new PrintStream(response, true, StandardCharsets.UTF_8)) {
                final var stdout = new Stdout(output);
                handler.invoke(
                        null,
                        new ByteArrayInputStream(credential.getBytes(StandardCharsets.UTF_8)),
                        options,
                        configuration,
                        stdout);
                final var expected =
                        "username=context\npassword=" + System.getenv(ContextHttpServer.GIT_TOKEN_ENV) + "\n\n";
                assertTrue(
                        expected.equals(response.toString(StandardCharsets.UTF_8)), "Unexpected credential response");
                response.reset();
                for (final var invalid : List.of(
                        credential.replace("protocol=https", "protocol=http"),
                        credential.replace("host=localhost:", "host=attacker.invalid:"),
                        credential.replace(gitPath, gitPath + "/other"))) {
                    final var rejected = assertThrows(
                            InvocationTargetException.class,
                            () -> handler.invoke(
                                    null,
                                    new ByteArrayInputStream(invalid.getBytes(StandardCharsets.UTF_8)),
                                    options,
                                    configuration,
                                    stdout));
                    assertEquals(
                            "Credential scope denied.",
                            assertInstanceOf(IOException.class, rejected.getCause())
                                    .getMessage());
                    assertTrue(response.size() == 0, "Rejected request wrote credential output");
                }
            }
        }
    }

    private Path timedGit(final String side, final Path delegate, final Path timings) throws IOException {
        final var script = temporary.resolve("timed-git-" + side);
        // Emit timings only. Git arguments and environment can contain credentials.
        Files.writeString(script, """
                #!/bin/bash
                started=$EPOCHREALTIME
                %s "$@"
                status=$?
                printf 'HTTPS_GIT side=%%s start=%%s end=%%s exit=%%s\\n' %s "$started" "$EPOCHREALTIME" "$status" >> %s
                exit "$status"
                """.formatted(shellQuote(delegate), side, shellQuote(timings)));
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        return script;
    }

    private static String shellQuote(final Path path) {
        return "'" + path.toString().replace("'", "'\"'\"'") + "'";
    }

    private ContextService boundFix(final ContextTestSupport fixture, final String head, final Path git) {
        final var identity = Map.of("id", 101, "node_id", "R", "full_name", "acme/primary", "default_branch", "main");
        final var target = Map.of(
                "version",
                "1",
                "repositoryId",
                "R",
                "repository",
                "acme/primary",
                "branch",
                "feature",
                "headSha",
                head,
                "upstreamId",
                "R",
                "upstream",
                "acme/primary",
                "number",
                "7",
                "pullRequestId",
                "PR7",
                "url",
                "https://github.com/acme/primary/pull/7");
        final var request = new LinkedHashMap<String, Object>(target);
        request.put("requesterId", "42");
        request.put("upstreamRef", "refs/heads/release/2.x");
        fixture.upstream.createContext("/repos/acme/primary", exchange -> {
            try (exchange) {
                final var path = exchange.getRequestURI().getPath();
                final var value =
                        switch (path) {
                            case "/repos/acme/primary" -> {
                                fixture.requests.add(path);
                                yield identity;
                            }
                            case "/repos/acme/primary/pulls/7" ->
                                Map.of(
                                        "number",
                                        7,
                                        "node_id",
                                        "PR7",
                                        "state",
                                        "open",
                                        "html_url",
                                        target.get("url"),
                                        "head",
                                        Map.of("repo", identity, "ref", "feature", "sha", head),
                                        "base",
                                        Map.of("repo", identity, "ref", "release/2.x", "sha", head));
                            case "/repos/acme/primary/git/ref/heads/release/2.x" ->
                                Map.of("ref", "refs/heads/release/2.x", "object", Map.of("sha", repository.old()));
                            default -> null;
                        };
                final var bytes = fixture.json.toString(value).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(value == null ? 404 : 200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        final var task = new MutableTask(TaskFixtures.task(Map.of(
                "id",
                "fix-7",
                "repository",
                "acme/primary",
                "number",
                7,
                "actorId",
                "42",
                "kind",
                "fix",
                "recovery",
                Map.of("fixTarget", target, "fixRequest", request))));
        task.recovery(Map.of("fixTarget", target, "fixRequest", request));
        final var configuration = fixture.configuration("");
        final var service = new ContextService(
                fixture.github,
                fixture.json,
                task.document(),
                fixture.clock,
                NOW.plusSeconds(60),
                new ContextBudget(4096, 16 * 1024 * 1024),
                configuration,
                new WorkerOptions.Source(WorkerOptions.SourceMode.git, "", 8, 8 * 1024 * 1024, 20),
                new TrustedGitStore(
                        fixture.root.resolve("private-fix"),
                        git.toString(),
                        Duration.ofSeconds(30),
                        8 * 1024 * 1024,
                        configuration.maxHttpBufferBytes(),
                        () -> "test-upstream-token"));
        fixture.services.add(service);
        return service;
    }

    @Test
    void nativeFixtureTransportsPreserveQuotedArgumentsAndExactRemoteMapping() throws Exception {
        final var fork = launcher(
                temporary.resolve("fork with 'quotes'"),
                ContextServiceTest.ForkTransport.class,
                repository.directory().toUri().toASCIIString());
        int index = 0;
        for (final var transport : List.of(
                List.of(repository.executable().toString(), "https://github.com/acme/primary.git"),
                List.of(fork.toString(), "https://github.com/acme/primary.git"),
                List.of(fork.toString(), "https://github.com/acme/extra.git"))) {
            final var target = temporary.resolve("clone 'quoted' " + index++);
            final var cloned = run(
                    temporary,
                    List.of(transport.getFirst(), "clone", "--template=", transport.getLast(), target.toString()),
                    Map.of(),
                    "");
            assertEquals(0, cloned.exit(), cloned.output());
            assertEquals(repository.head(), git(target, "rev-parse", "HEAD").strip());
            assertEquals(repository.old(), git(target, "rev-parse", "v1^{}").strip());
            assertEquals("tag", git(target, "cat-file", "-t", "v1").strip());
            assertEquals("source\n", Files.readString(target.resolve("src/code.txt")));
            assertEquals("guide\n", Files.readString(target.resolve("docs/guide.txt")));
            // Spaces, quotes, shell syntax and URL substrings must remain one literal argument.
            final var literal = "https://github.com/acme/primary.git 'quoted' ; $(touch unexpected)";
            final var configured = run(
                    temporary,
                    List.of(transport.getFirst(), "-C", target.toString(), "config", "test.literal", literal),
                    Map.of(),
                    "");
            assertEquals(0, configured.exit(), configured.output());
            assertEquals(literal, git(target, "config", "test.literal").strip());
            assertFalse(Files.exists(temporary.resolve("unexpected")));
        }
    }

    private void assertOriginAuthenticates(
            final Path repo,
            final String origin,
            final Path certificate,
            final List<String> credentialCommand,
            final Map<String, String> environment)
            throws Exception {
        assertEquals(origin, git(repo, "remote", "get-url", "origin").strip());
        // Git appends the credential action (get/store/erase) to the helper command.
        final var command = String.join(
                " ",
                credentialCommand.subList(0, credentialCommand.size() - 1).stream()
                        .map(it -> "'" + it.replace("'", "'\\''") + "'")
                        .toList());
        final var listed = run(
                repo,
                List.of(
                        "git",
                        "-c",
                        "http.sslCAInfo=" + certificate,
                        "-c",
                        "credential.useHttpPath=" + true,
                        "-c",
                        "credential.helper=!" + command,
                        "ls-remote",
                        "origin",
                        "HEAD"),
                environment,
                "");
        assertEquals(0, listed.exit(), listed.output());
        assertTrue(listed.output().contains(repository.head() + "\tHEAD"), listed.output());
    }

    private static List<String> helper(final Path store, final List<String> flags, final String... operation) {
        return helper(AgentBrokerSource.class, store, flags, operation);
    }

    private static List<String> helper(
            final Class<?> entryPoint, final Path store, final List<String> flags, final String... operation) {
        final var command = TestJava.cappedJavaCommand(
                "-Djavax.net.ssl.trustStore=" + store,
                "-Djavax.net.ssl.trustStorePassword=" + STORE_PASSWORD,
                "-Djavax.net.ssl.trustStoreType=PKCS12",
                "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                entryPoint.getName());
        command.addAll(flags);
        command.addAll(List.of(operation));
        return command;
    }

    private Result run(
            final Path directory, final List<String> command, final Map<String, String> environment, final String input)
            throws Exception {
        final var log = Files.createTempFile(temporary, "process-", ".log");
        final var builder = new ProcessBuilder(command)
                .directory(directory.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile());
        builder.environment().clear();
        builder.environment()
                .putAll(Map.of(
                        "PATH",
                        "/usr/bin:/bin",
                        "HOME",
                        temporary.toString(),
                        "LANG",
                        "C",
                        "GIT_CONFIG_NOSYSTEM",
                        "1",
                        "GIT_CONFIG_GLOBAL",
                        "/dev/null",
                        "GIT_TERMINAL_PROMPT",
                        "0"));
        builder.environment().putAll(environment);
        final var helper =
                command.contains(AgentBrokerSource.class.getName()) || command.contains(History.class.getName());
        final var label = helper
                ? List.of(
                                "untrusted-init",
                                "trusted-init",
                                "history",
                                "policy-denied-expand",
                                "collision-denied-expand",
                                "accepted-expand",
                                "fetch-upstream",
                                "failed-fetch-upstream",
                                "denied-protocol")
                        .get(diagnosticHelper++)
                : "local-fixture";
        final var recordingDirectory = System.getenv("BROKER_HELPER_RECORDINGS");
        if (helper
                && recordingDirectory != null
                && List.of("history", "fetch-upstream", "failed-fetch-upstream").contains(label)) {
            final var recording = Path.of(recordingDirectory);
            final var instrumented = new ArrayList<>(command);
            instrumented.addAll(
                    1,
                    List.of(
                            "-Xlog:jfr*=off",
                            "-XX:StartFlightRecording=settings=" + recording.resolve("phases.jfc") + ",filename="
                                    + recording.resolve(label + ".jfr") + ",dumponexit=true"));
            builder.command(instrumented);
        }
        final var started = System.nanoTime();
        final var process = builder.start();
        if (helper) {
            diagnosticProcess(process, label, "start", started);
        }
        try (final var owned = new OwnedTestProcess(process, log)) {
            try (final var stdin = process.getOutputStream()) {
                stdin.write(input.getBytes(StandardCharsets.UTF_8));
            }
            if (helper) {
                diagnosticProcess(process, label, "wait", started);
            }
            assertTrue(owned.waitFor(Duration.ofSeconds(30)), "Child exceeded test deadline");
            if (helper) {
                diagnosticProcess(process, label, "exit-observed", started);
            }
            final var result = new Result(process.exitValue(), Files.readString(log));
            if (helper) {
                diagnosticProcess(process, label, "before-cleanup", started);
                // Emit only the two exact, already allowlisted failure classifications, never child output.
                if (Files.size(log) <= 4096) {
                    final var output = Files.readString(log);
                    if (FETCH_FAILURE.matcher(output).matches()) {
                        System.out.println("HTTPS_FAILURE label=" + label + " stage=git_fetch code=GIT_EXIT");
                    } else if (VALIDATION_FAILURE.matcher(output).matches()) {
                        System.out.println("HTTPS_FAILURE label=" + label + " stage=validation code=REJECTED");
                    }
                }
            }
            return result;
        }
    }

    private void diagnosticProcess(final Process process, final String label, final String phase, final long started) {
        System.out.println("HTTPS_HELPER label=" + label + " phase=" + phase + " pid=" + process.pid()
                + " start=" + process.info().startInstant().orElse(null) + " wall=" + Instant.now()
                + " nano=" + System.nanoTime() + " elapsedNanos=" + (System.nanoTime() - started)
                + " methodElapsedNanos=" + (System.nanoTime() - diagnosticMethodStart)
                + " exit=" + (process.isAlive() ? "unobserved" : process.exitValue()));
    }

    private record Result(int exit, String output) {}
}
