/*
 * Copyright (c) 2026 - Yupiik SAS - https://yupiik.io/
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.yupiik.ia.agent.core.skills;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.yupiik.ia.agent.core.configuration.CodingAgentConfiguration;
import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FrontmatterParserTest {
    private final FrontmatterParser parser = new FrontmatterParser$FusionSubclass(FrontmatterParser::new);

    @Test
    void readsOnlyTopLevelMetadataAndPreservesBody() {
        final var body = "\r\n# Heading\r\n  Instructions.  \n---\r\n";
        assertEquals(
                new FrontmatterParser.ParsedSkill("tool", "See https://example.test/a#b: now", body),
                parse("\uFEFF---\r\n'name' : tool\r\nmetadata:\r\n  name: nested\r\n  description: ignored\r\n"
                        + "description: See https://example.test/a#b: now # comment\r\n...\r\n" + body));
    }

    @Test
    void decodesQuotedScalarsAndKeepsHashesInsideQuotes() {
        assertEquals(
                new FrontmatterParser.ParsedSkill("it's # literal\\", "Quote: \"x\"\nA B \uD83D\uDE00", ""),
                parse("---\nname: 'it''s # literal\\' # comment\n"
                        + "\"description\": \"Quote: \\\"x\\\"\\n\\x41 \\u0042 \\U0001F600\" # comment\n---"));
    }

    @Test
    void foldsIndentedPlainAndQuotedLines() {
        assertEquals(
                new FrontmatterParser.ParsedSkill("two words\nnext paragraph", "first line\nnew paragraph", "Body"),
                parse("---\nname: 'two\n  words\n\n  next paragraph'\n"
                        + "description: first\n  line\n\n  new paragraph # comment\n---\nBody"));
        assertEquals(
                "joined without a line break",
                parse("---\ndescription: \"joined \\\n  without a line break\"\n---")
                        .description());
    }

    @Test
    void parsesLiteralScalarsWithIndentationAndChomping() {
        assertEquals(
                new FrontmatterParser.ParsedSkill("literal  \n---\n  # not a comment", "next\n\n", "Body"),
                parse("---\r\nname: |-2 # comment\r\n  literal  \r\n  ---\r\n    # not a comment\r\n\r\n"
                        + "description: |2+\r\n  next\r\n\r\n---\r\nBody"));
    }

    @Test
    void foldsBlocksWithoutFoldingParagraphsOrMoreIndentedLines() {
        assertEquals(
                "first second\n\n  indented\n  still indented\nnormal\nnew paragraph\n",
                parse("---\ndescription: >\n  first\n  second\n\n    indented\n    still indented\n"
                                + "  normal\n\n  new paragraph\n\n---")
                        .description());
    }

    @Test
    void ignoresUnsupportedAndMalformedValuesWithoutLosingOtherFields() {
        final var body = "\n# Heading\n  Instructions.  \n";
        assertEquals(
                new FrontmatterParser.ParsedSkill("working", "Instructions.", body),
                parse("---\nname: working\nname: [bad, value]\nname: \"\\uD800\"\nname: \"unterminated\n"
                        + "description: !unsupported tag\ndescription:\n  nested: not a scalar\n"
                        + "description: 'closed'junk\ndescription: |0\n  not a valid block\n---\n" + body));
    }

    @Test
    void appliesFallbacksAndTreatsPlainValuesAsStrings() {
        assertEquals(
                new FrontmatterParser.ParsedSkill("false", "null", ""),
                parse("---\nname: false\ndescription: null\n---"));
        final var body = "\n# Heading\n\n First instruction. \n";
        assertEquals(
                new FrontmatterParser.ParsedSkill("last", "First instruction.", body),
                parse("---\nname: first\nname: last\nname: ''\ndescription: before\ndescription: |\n---\n" + body));
        assertEquals(new FrontmatterParser.ParsedSkill("fallback", "# Heading", " # Heading\n"), parse(" # Heading\n"));
    }

    @Test
    void requiresAnExactLeadingAndClosingFence() {
        final var unclosed = "---\nname: ignored\n--- \n";
        assertEquals(new FrontmatterParser.ParsedSkill("fallback", "---", unclosed), parse("\uFEFF" + unclosed));
        final var later = "\n---\nname: ignored\n---\n";
        assertEquals(new FrontmatterParser.ParsedSkill("fallback", "---", later), parse(later));
    }

    @Test
    void rejectsOversizedHeadersButDoesNotLimitTheBody() {
        final var longLine = "x".repeat(256 * 1024);
        assertMarkdown("---\nname: ignored\n# " + longLine + "\n---\nBody");
        assertMarkdown("---\nname: ignored\n" + "#\n".repeat(4096) + "---\nBody");
        assertEquals(
                new FrontmatterParser.ParsedSkill("valid", "metadata", longLine),
                parse("---\nname: valid\ndescription: metadata\n---\n" + longLine));
    }

    @Test
    void discoveryStopsBeforeALongBodyWhenDescriptionIsPresent() throws IOException {
        final var head = "\uFEFF---\r\nname: valid\r\ndescription: >-\r\n  first\r\n  second\r\n...\r\n";
        assertEquals(
                new FrontmatterParser.Metadata("valid", "first second"), discoverBefore(head, "x".repeat(1_000_000)));
    }

    @Test
    void discoveryStopsAfterTheFirstMeaningfulBodyLine() throws IOException {
        final var bodyPrefix = "\r\n # Heading\r\n  First instruction.  \r\n";
        final var tail = "x".repeat(1_000_000);
        assertEquals(
                new FrontmatterParser.Metadata("fallback", "First instruction."), discoverBefore(bodyPrefix, tail));
        assertEquals(
                new FrontmatterParser.Metadata("valid", "First instruction."),
                discoverBefore("---\rname: valid\rdescription: ''\r---\r" + bodyPrefix, tail));
    }

    @Test
    void discoveryBoundsUnterminatedHeaderAndBodyLines() throws IOException {
        final var limit = 256 * 1024;
        final var head = "---\nname: ignored\n";
        final var longLine = "x".repeat(limit);
        assertEquals(
                new FrontmatterParser.Metadata("fallback", "---"),
                discoverBefore(head + longLine.substring(head.length()), longLine));
        assertEquals(new FrontmatterParser.Metadata("fallback", longLine), discoverBefore(longLine, longLine));
        assertEquals(
                longLine + " tail", parser.parse(longLine + " tail", "fallback").description());
    }

    @Test
    void discoveryHandlesSplitCrLfAndExactHeaderLimits() {
        // Put the closing fence's CR in the last slot of the first buffer.
        final var head = "---\nname: valid\n#";
        parse(head + "x".repeat(8192 - head.length() - 5) + "\n...\r\nBody");
        final var limit = 256 * 1024;
        parse("\uFEFF" + head + "x".repeat(limit - head.length() - 4) + "\n...");
        parse(head + "x".repeat(limit - head.length() - 6) + "\n...\r\nBody");
        assertMarkdown(head + "x".repeat(limit - head.length() - 5) + "\n...\r\nBody");
        parse("---\nname: valid\n" + "#\n".repeat(4095) + "---\nBody");
    }

    @Test
    void filesystemCatalogKeepsDirectoryIdentityAndFullLoadIsUnchanged(@TempDir final Path root) throws IOException {
        final var skillDir = Files.createDirectory(root.resolve("directory-name"));
        final var body = "# Heading\r\n First instruction. \r\n" + "x".repeat(1_000_000);
        final var raw = "\uFEFF---\r\nname: declared-name\r\n---\r\n" + body;
        Files.writeString(skillDir.resolve("SKILL.md"), raw);
        final var loader = new DefaultSkillLoader(parser) {
            @Override
            public List<Path> skillDirectories(final CodingAgentConfiguration configuration, final Path workingDir) {
                return List.of(workingDir);
            }
        };
        assertEquals(
                List.of(new SkillLocator.SkillDescriptor("directory-name", "First instruction.")),
                loader.catalog(null, root));
        assertEquals(raw, loader.load(null, root, "directory-name", null));
    }

    @Test
    void readsStructuredFrontmatterAndPreservesBody() {
        final var body = "\r\n# Instructions\r\n  Body.  \n---\r\n";
        assertEquals(
                new FrontmatterParser.Document(
                        Map.of(
                                "name",
                                "reviewer",
                                "tools",
                                List.of("read", "grep"),
                                "model",
                                Map.of("provider", "local", "name", "default")),
                        body),
                parser.parseDocument("\uFEFF---\r\nname: reviewer\r\ntools:\r\n- read\r\n- 'grep'\r\n"
                        + "model:\r\n  provider: local\r\n  name: default\r\n...\r\n" + body));
    }

    @Test
    void rejectsMissingMalformedAndOversizedDocumentHeaders() {
        assertNull(parser.parseDocument("# Markdown\n---\nname: late\n---"));
        assertNull(parser.parseDocument("---\nname: unclosed\n--- "));
        assertNull(parser.parseDocument("---\n- not a mapping\n---"));
        assertNull(parser.parseDocument("---\nname: valid\nnot a mapping entry\n---"));
        assertNull(parser.parseDocument("---\ntools: [unclosed\n---"));
        assertNull(parser.parseDocument("---\n#" + "x".repeat(256 * 1024) + "\n---"));
        assertNull(parser.parseDocument("---\n" + "#\n".repeat(4097) + "---"));
        final var body = "x".repeat(256 * 1024);
        assertEquals(new FrontmatterParser.Document(Map.of(), body), parser.parseDocument("---\n---\n" + body));
    }

    @Test
    void rejectsStructuredHeaderThatWouldLoseToolsWithoutChangingSkillFallbacks() {
        final var raw = "---\nname: reviewer\ndescription: Done. # comment\n  tools: []\n---\nBody";
        assertNull(parser.parseDocument(raw));
        assertEquals(new FrontmatterParser.ParsedSkill("reviewer", "Done.", "Body"), parse(raw));
    }

    private FrontmatterParser.Metadata discoverBefore(final String prefix, final String tail) throws IOException {
        try (final var reader = new StringReader(prefix + tail) {
            private int remaining = prefix.length();

            @Override
            public int read(final char[] buffer, final int offset, final int length) throws IOException {
                if (remaining <= 0 || length > 8192) {
                    throw new IOException("Discovery read past the allowed prefix or requested an oversized buffer");
                }
                final var count = super.read(buffer, offset, Math.min(remaining, length));
                remaining -= count;
                return count;
            }
        }) {
            return parser.readMetadata(reader, "fallback");
        }
    }

    private void assertMarkdown(final String body) {
        assertEquals(new FrontmatterParser.ParsedSkill("fallback", "---", body), parse(body));
    }

    private FrontmatterParser.ParsedSkill parse(final String raw) {
        final var parsed = parser.parse(raw, "fallback");
        try (final var reader = new StringReader(raw)) {
            assertEquals(
                    new FrontmatterParser.Metadata(parsed.name(), parsed.description()),
                    parser.readMetadata(reader, "fallback"));
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        return parsed;
    }
}
