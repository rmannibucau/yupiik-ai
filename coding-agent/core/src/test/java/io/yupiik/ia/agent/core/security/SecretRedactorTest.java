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
package io.yupiik.ia.agent.core.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.fusion.testing.Fusion;
import io.yupiik.fusion.testing.FusionSupport;
import io.yupiik.ia.agent.core.agent.SystemPromptBuilder;
import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import io.yupiik.ia.agent.core.configuration.ConfigurationTestModule;
import io.yupiik.ia.agent.core.configuration.SecretRedactionMode;
import io.yupiik.ia.agent.core.llm.ChatSettings;
import io.yupiik.ia.agent.core.llm.Message;
import io.yupiik.ia.agent.core.llm.ToolCall;
import io.yupiik.ia.agent.core.skills.DefaultSkillLoader;
import io.yupiik.ia.agent.core.skills.FrontmatterParser;
import io.yupiik.ia.agent.core.skills.SkillLocator;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Deterministic matcher/redactor tests, independent of the process environment (no env files, no
 * env names). Uses self-contained {@code YCA_TEST_*} style values so no real credential is touched
 * and the dev box environment can never influence the outcome.
 */
class SecretRedactorTest {
    private static final String GITHUB = "github_pat_abcdefghijklmnopqrstuvwxyz0123456789ABCDEFGHIJKLMNOPQRSTUVW";
    private static final String OPENAI = "sk-proj-abcdefghijklmnopqrstuvwxyz0123456789ABCDEFGHIJK";
    private static final String AWS = "AKIAIOSFODNN7EXAMPLE";

    /* ---------- helpers ---------- */

    private static SecretRedactor redactorWithMatchers(final CodingAgentConfiguration config) {
        final var registry =
                new SecretRegistry(config, List.of(new WellKnownPrefixesSecretMatcher()), new SecretVault(), null);
        registry.injectTestHarvest(List.of()); // no env harvesting in tests
        return new SecretRedactor(registry, null);
    }

    private static SecretRegistry registryWithHarvest(
            final CodingAgentConfiguration config, final List<String> values) {
        final var registry =
                new SecretRegistry(config, List.of(new WellKnownPrefixesSecretMatcher()), new SecretVault(), null);
        registry.injectTestHarvest(values);
        return registry;
    }

    @Nested
    @FusionSupport(modules = DefaultsModule.class)
    class Defaults {
        @Fusion
        private CodingAgentConfiguration config;

        @Test
        void outboundPreservesNullContentWhenUnchanged() {
            final var redactor = redactorWithMatchers(config);
            final var call =
                    new ToolCall("call_one", "function", new ToolCall.FunctionCall("diagnostic_echo", "{}"), 0);
            final var messages = List.of(Message.assistant(null, List.of(call)), Message.assistant(null, null));
            final var event = new OutboundLlmRequest(messages, ChatSettings.EMPTY, "s");

            redactor.onOutbound(event);

            assertSame(messages, event.messages());
            assertNull(event.messages().getFirst().content());
            assertEquals(List.of(call), event.messages().getFirst().toolCalls());
        }

        @Test
        void outboundRedactsToolArgumentsWithNullContent() {
            final var redactor = redactorWithMatchers(config);
            final var arguments = "{\"token\":\"" + GITHUB + "\"}";
            final var call =
                    new ToolCall("call_one", "function", new ToolCall.FunctionCall("diagnostic_echo", arguments), 0);
            final var message =
                    new Message("assistant", null, "agent", List.of(call), null, Map.of("thinking", "A brief summary"));
            final var event = new OutboundLlmRequest(List.of(message), ChatSettings.EMPTY, "s");

            redactor.onOutbound(event);

            final var redacted = event.messages().getFirst();
            assertNull(redacted.content());
            assertEquals(message.role(), redacted.role());
            assertEquals(message.name(), redacted.name());
            assertEquals(message.others(), redacted.others());
            final var redactedCall = redacted.toolCalls().getFirst();
            assertEquals(call.id(), redactedCall.id());
            assertEquals(call.type(), redactedCall.type());
            assertEquals(call.index(), redactedCall.index());
            assertEquals(call.function().name(), redactedCall.function().name());
            assertFalse(redactedCall.function().arguments().contains(GITHUB));
            assertEquals(arguments, redactor.restore(redactedCall.function().arguments(), "s"));
            assertEquals(arguments, message.toolCalls().getFirst().function().arguments());
        }

        @Test
        void outboundFailModeRejectsSecretsInToolArgumentsWithNullContent() {
            final var modes = new SecretSessionModes();
            modes.set("s", SecretRedactionMode.FAIL);
            final var redactor = new SecretRedactor(registryWithHarvest(config, List.of(GITHUB)), modes);
            final var call =
                    new ToolCall("call_one", "function", new ToolCall.FunctionCall("diagnostic_echo", GITHUB), 0);
            final var event =
                    new OutboundLlmRequest(List.of(Message.assistant(null, List.of(call))), ChatSettings.EMPTY, "s");

            assertThrows(SecretRedactionException.class, () -> redactor.onOutbound(event));
        }

        @Test
        void wellKnownPrefixes() {
            final var matcher = new WellKnownPrefixesSecretMatcher();
            assertTrue(matcher.matches(GITHUB));
            assertTrue(matcher.matches(OPENAI));
            assertTrue(matcher.matches(AWS));
            assertFalse(matcher.matches("not a secret value"));
            assertFalse(matcher.matches("ghp_short")); // below min body length
            // replace keeps the prefix and the length
            final var replaced = matcher.replace(GITHUB);
            assertEquals(GITHUB.length(), replaced.length());
            assertTrue(replaced.startsWith("github_pat_"));
            assertNotEquals(GITHUB, replaced);
        }

        @Test
        void connectionUri() {
            final var m = new ConnectionUriSecretMatcher();
            final var uri = "postgres://user:secretpassword@db.example.com:5432/app";
            assertTrue(m.matches(uri));
            final var replaced = m.replace(uri);
            assertTrue(replaced.startsWith("postgres://"));
            assertTrue(replaced.endsWith("@db.example.com:5432/app"));
            assertFalse(replaced.contains("secretpassword"));
        }

        @Test
        void jwt() {
            final var m = new JwtSecretMatcher();
            final var jwt =
                    "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c";
            assertTrue(m.matches(jwt));
            final var replaced = m.replace(jwt);
            assertEquals(jwt.length(), replaced.length());
            assertNotEquals(jwt, replaced);
        }

        @Test
        void pemBlock() {
            final var m = new PemKeySecretMatcher();
            final var pem = """
                -----BEGIN RSA PRIVATE KEY-----
                MIIBPAIBAAJBANW5mQeCzPz4f0vXjQoQt9a0aBcKqYk8EfJn8HfT/ygZ7XqE+9L3
                A0oLvZ1YcVamGq2XkD1iQ0nFjGwu7TmcycECAwEAAQ==
                -----END RSA PRIVATE KEY-----
                """.trim();
            assertTrue(m.matches(pem));
            final var replaced = m.replace(pem);
            assertTrue(replaced.startsWith("-----BEGIN RSA PRIVATE KEY-----"));
            assertTrue(replaced.endsWith("-----END RSA PRIVATE KEY-----"));
            assertNotEquals(pem, replaced);
        }

        @Test
        void harvestAndAssignment() {
            final var password = "YCA_TEST_SECRET_BREVO_xkeysib0123456789abcdef";
            final var redactor =
                    new SecretRedactor(registryWithHarvest(config, List.of(password)), new SecretSessionModes());
            // a secret value appearing inline is redacted
            final var redacted = redactor.redact("Authorization: Bearer " + password, null);
            assertFalse(redacted.contains(password));
            // a value named *_PASSWORD is caught by the harvest path (exact value match)
            final var redacted2 = redactor.redact("MY_APP_PASSWORD=" + password, null);
            assertFalse(redacted2.contains(password));
        }

        @Test
        void harvestedTokenKeepsPrefixAndRestores() {
            // a harvested prefix-token must be disguised through the matcher (prefix preserved) just like
            // an inline one, and still round-trip through the provenance vault.
            final var ghp = "ghp_" + "0aBcDeFgHiJkLmNoPqRsTuVwXyZ1234567890aB";
            final var pat = "github_pat_" + "0aBcDeFgHiJkLmNoPqRsTuVwXyZ1234567890aBcDeFgH";
            final var redactor =
                    new SecretRedactor(registryWithHarvest(config, List.of(ghp, pat)), new SecretSessionModes());
            final var text = "Authorization: Bearer " + ghp + " and " + pat;
            final var redacted = redactor.redact(text, "s");
            // the real values never leak
            // the real values never leak
            assertFalse(redacted.contains(ghp));
            assertFalse(redacted.contains(pat));
            // prefix is preserved for both families, body is regenerated
            assertTrue(redacted.startsWith("Authorization: Bearer ghp_"));
            assertFalse(redacted.contains("ghp_" + ghp.substring(4)), "ghp body must be regenerated");
            assertTrue(redacted.contains("github_pat_"));
            assertFalse(redacted.contains("github_pat_" + pat.substring("github_pat_".length())));
            // the fakes round-trip back to the real values
            final var restored = redactor.restore(redacted, "s");
            assertTrue(restored.contains(ghp));
            assertTrue(restored.contains(pat));
        }

        @Test
        void restoreOnlyEmitted() {
            final var redactor = redactorWithMatchers(config);
            final var value = "sk-ant-api03-abcdefghijklmnopqrstuvwxyz0123456789ABCDEF";
            final var redacted = redactor.redact(value, "s");
            assertNotEquals(value, redacted);
            // provenance: restoring brings the emitted fake back to the real value
            assertEquals(value, redactor.restore(redacted, "s"));
            // a model-invented token (never emitted by us) is left untouched on restore
            final var invented = "sk-proj-0000000000000000000000000000000000000000";
            assertEquals(invented, redactor.restore(invented, "s"));
        }

        @Test
        void provenanceAndCleanupAreSessionScoped() {
            final var modes = new SecretSessionModes();
            final var redactor = new SecretRedactor(registryWithHarvest(config, List.of(GITHUB)), modes);
            final var first = redactor.redact(GITHUB, "first");
            final var second = redactor.redact(GITHUB, "second");
            assertEquals(first, redactor.restore(first, "second"));
            assertEquals(second, redactor.restore(second, "first"));
            assertEquals(GITHUB, redactor.restore(first, "first"));
            modes.set("first", SecretRedactionMode.FAIL);
            modes.set("second", SecretRedactionMode.PASSTHROUGH);
            redactor.closeSession("first");
            assertEquals(first, redactor.restore(first, "first"));
            assertEquals(GITHUB, redactor.restore(second, "second"));
            assertEquals(config.secrets().mode(), redactor.modeFor("first"));
            assertEquals(SecretRedactionMode.PASSTHROUGH, redactor.modeFor("second"));
        }

        @Test
        void missingIdentityRedactsButNeverRestoresOrSharesModes() {
            final var modes = new SecretSessionModes();
            modes.set(null, SecretRedactionMode.PASSTHROUGH);
            final var redactor = new SecretRedactor(registryWithHarvest(config, List.of(GITHUB)), modes);
            for (final var identity : new String[] {null, "", " "}) {
                final var fake = redactor.redact(GITHUB, identity);
                assertNotEquals(GITHUB, fake);
                assertEquals(fake, redactor.restore(fake, identity));
                assertEquals(fake, redactor.restore(fake, "named"));
                assertEquals(0, redactor.registry().vault().count(identity));
            }
            final var named = redactor.redact(GITHUB, "named");
            redactor.closeSession(null);
            redactor.closeSession("");
            assertEquals(GITHUB, redactor.restore(named, "named"));
            assertEquals(named, redactor.restore(named, null));
        }

        @Test
        void explicitHistoryInheritanceIsSelectiveAndChildOwned() {
            final var redactor = redactorWithMatchers(config);
            final var inherited = redactor.redact(GITHUB, "parent");
            final var unrelated = redactor.redact(OPENAI, "parent");
            redactor.inheritHistory("parent", "child", "History: " + inherited);
            assertEquals(GITHUB, redactor.restore(inherited, "child"));
            assertEquals(unrelated, redactor.restore(unrelated, "child"));
            assertEquals(inherited, redactor.restore(inherited, "sibling"));
            redactor.closeSession("parent");
            assertEquals(GITHUB, redactor.restore(inherited, "child"));
            final var own = redactor.redact(AWS, "child");
            assertEquals(own, redactor.restore(own, "parent"));
            redactor.closeSession("child");
            assertEquals(inherited, redactor.restore(inherited, "child"));
            assertEquals(own, redactor.restore(own, "child"));
        }

        @Test
        void projectPromptUsesOwningIdentity(@TempDir final Path project) throws Exception {
            Files.writeString(project.resolve("AGENTS.md"), "Project token: " + GITHUB);
            final var redactor = redactorWithMatchers(config);
            final var builder = new SystemPromptBuilder(
                    new SkillLocator(List.of(new DefaultSkillLoader(new FrontmatterParser()))),
                    config,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    redactor,
                    project);
            builder.attachSession("prompt-owner");
            final var prompt = builder.build();
            assertFalse(prompt.contains(GITHUB));
            assertTrue(redactor.restore(prompt, "prompt-owner").contains(GITHUB));
            assertEquals(prompt, redactor.restore(prompt, "other"));
            assertThrows(IllegalStateException.class, () -> builder.attachSession("other"));
        }

        @Test
        void modePassthroughDoesNothing() {
            final var modes = new SecretSessionModes();
            modes.set("s", SecretRedactionMode.PASSTHROUGH);
            final var redactor = new SecretRedactor(registryWithHarvest(config, List.of(GITHUB)), modes);
            assertEquals(GITHUB, redactor.redact(GITHUB, "s"));
        }

        @Test
        void equalLengthSecretsRestoreIndividually() {
            // two harvested secrets with the same length must get DISTINCT fakes and restore to their
            // OWN value (the old 'x'-fill placeholder collapsed them into the same fake and restored one
            // for the other).
            final var a = "sup3rS3cr3t-smoketest-password";
            final var b = "another-secret-value-of-29c!!";
            final var redactor =
                    new SecretRedactor(registryWithHarvest(config, List.of(a, b)), new SecretSessionModes());
            final var redacted = redactor.redact("first=" + a + " second=" + b, "s");
            assertFalse(redacted.contains(a), "first secret must be redacted");
            assertFalse(redacted.contains(b), "second secret must be redacted");
            // the two fakes are distinct (no shared placeholder)
            final var restored = redactor.restore(redacted, "s");
            assertTrue(restored.contains("first=" + a), "first restores to its own value: " + restored);
            assertTrue(restored.contains("second=" + b), "second restores to its own value: " + restored);
        }

        @Test
        void configuredPrefixMatcher() {
            // ConfiguredPrefixSecretMatcher builds from config; here we test its empty (no config) path
            // and rely on the config-driven test in the registry test for the actual prefixes wiring.
            final var empty = new ConfiguredPrefixSecretMatcher(config);
            assertFalse(empty.matches(GITHUB)); // no configured prefixes -> nothing matches
        }
    }

    @Nested
    @FusionSupport(modules = PatternsModule.class)
    class Patterns {
        @Test
        void configuredPatternsKeepFindAnchorsLimitsExclusionsAndFreshMatchers(
                @Fusion final CodingAgentConfiguration config) {
            final var registry = new SecretRegistry(config, List.of(), new SecretVault(), List.of());
            final var redactor = new SecretRedactor(registry, new SecretSessionModes());
            final var text = "unchanged\nYCA$1234\nYCA$0000\nYCA$12345\n";
            final var redacted = redactor.redact(text, "s");
            assertFalse(redacted.contains("\nYCA$1234\n"), redacted);
            assertTrue(redacted.startsWith("unchanged\n"), redacted);
            assertTrue(redacted.endsWith("\nYCA$0000\nYCA$12345\n"), redacted);
            assertEquals(text, redactor.restore(redacted, "s"));
            assertEquals(redacted, redactor.redact(text, "s"));
            assertEquals("no match", redactor.redact("no match", "s"));
            assertEquals(text, redactor.restore(redactor.redact(text, "other"), "other"));
        }
    }

    public static class DefaultsModule extends ConfigurationTestModule {}

    public static class PatternsModule extends ConfigurationTestModule {
        public PatternsModule() {
            super(Map.of("yca.secrets.patterns", "[,(?m)^YCA\\$[0-9]{4}$", "yca.secrets.exclude", "YCA\\$0000"));
        }
    }
}
