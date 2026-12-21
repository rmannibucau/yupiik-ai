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
package io.yupiik.ia.agent.core.permissions;

import io.yupiik.ia.agent.core.configuration.AgentMode;
import io.yupiik.ia.agent.core.configuration.BashPermissionsConfiguration;
import io.yupiik.ia.agent.core.configuration.CommandArgumentsConfiguration;
import io.yupiik.ia.agent.core.configuration.CommandOptionsConfiguration;
import io.yupiik.ia.agent.core.configuration.CommandPermissionConfiguration;
import io.yupiik.ia.agent.core.configuration.PermissionMode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Compiles the {@code yca.permissions.bash.rules} configuration into fast matchers and evaluates
 * bash commands against them.
 *
 * <p>The command is split into segments on {@code &&}, {@code ||}, {@code ;}, {@code |}, single {@code &}
 * and newlines with a quote aware tokenizer (line continuations and pipelines spanning several lines are
 * supported). Every segment must match a rule resolving to {@code all}/{@code yolo} for the active agent
 * mode for the whole command to be auto-allowed; redirections, backticks and excluded options
 * make the segment fall back to the normal ask/gate flow.</p>
 *
 * <p>Command substitutions {@code $( ... )} are verified recursively instead of being blanket-denied:
 * the substituted command is evaluated against effective rules plus the configured fallback.</p>
 *
 * <p>Shell control keywords ({@code for}, {@code if}, {@code while}, {@code do}, {@code done}...) are syntax,
 * not commands: they are skipped, but each real command is still evaluated segment by segment.</p>
 */
public final class BashRules {

    /**
     * Result of a command evaluation: whether the command is auto-allowed, its arity-style prefix and,
     * when denied, the first segment that was not auto-allowed plus {@link Cause why}.
     */
    public record Evaluation(boolean allowed, String prefix, String deniedSegment, Cause deniedCause) {}

    /** Why a bash segment was not auto-allowed by the rules, used to explain approval prompts and denials. */
    public enum Cause {
        /** No configured rule matched the segment. */
        NO_MATCH,
        /** A rule matched but resolves to interactive approval (ask/auto_edit) in the active mode. */
        NOT_YOLO,
        /** The segment carries a redirection, a backtick, or a $() group that could not be verified read-only. */
        REDIRECT_OR_SUBSTITUTION
    }

    private BashRules() {
        // no-op
    }

    public static Compiled compile(final BashPermissionsConfiguration configuration) {
        return compile(configuration, List.of());
    }

    public static Compiled compile(final List<CommandPermissionConfiguration> rules) {
        return compile(new BashPermissionsConfiguration(rules, null, 0));
    }

    static Compiled compile(
            final BashPermissionsConfiguration configuration, final List<CommandPermissionConfiguration> overrides) {
        final var config = configuration == null ? new BashPermissionsConfiguration(null, null, 0) : configuration;
        final var rules = new LinkedHashSet<>(Compiled.rawCompile(config.rules()));
        rules.addAll(Compiled.rawCompile(overrides));
        rules.addAll(Compiled.rawCompile(config.shellRules()));
        final var inner = new LinkedHashSet<>(Compiled.rawCompile(config.substitutionRules()));
        inner.addAll(rules);
        final var wrappers = Set.copyOf(config.wrapperExclusions());
        final var redirects = Set.copyOf(config.toleratedRedirects());
        final var substitutions = new Compiled(List.copyOf(inner), null, wrappers, redirects);
        return new Compiled(List.copyOf(rules), substitutions, wrappers, redirects);
    }

    private static Excludes compileExcludes(final List<CommandOptionsConfiguration> excludeOptions) {
        final var exact = new HashSet<String>();
        final var longOptions = new ArrayList<String>();
        final var sequences = new ArrayList<List<String>>();
        if (excludeOptions != null) {
            for (final CommandOptionsConfiguration unit : excludeOptions) {
                if (unit == null) {
                    continue;
                }
                final var options = unit.normalizedOptions();
                if (options.isEmpty()) {
                    continue;
                }
                if (options.size() == 1) {
                    final var option = options.get(0);
                    if (option.startsWith("--")) {
                        longOptions.add(option);
                    } else {
                        exact.add(option);
                    }
                } else {
                    sequences.add(options);
                }
            }
        }
        return new Excludes(exact, longOptions, sequences);
    }

    public static final class Compiled {
        // shell control keywords are syntax markers, not commands: they never execute anything by themselves
        private static final Set<String> STRUCTURAL_HEAD =
                Set.of("for", "while", "until", "if", "then", "else", "elif", "do", "done", "fi", "break", "continue");
        // command substitution placeholders introduced by mask(command)
        private static final String SUBSTITUTION_PREFIX = "YCA_SUB_";
        // guard against pathological nested $($($(...))) commands
        private static final int MAX_SUBSTITUTION_DEPTH = 32;

        private final List<CompiledRule> rules;
        private final Compiled substitutionRules;
        private final Set<String> wrapperExclusions;
        private final Set<String> toleratedRedirects;

        private Compiled(
                final List<CompiledRule> rules,
                final Compiled substitutionRules,
                final Set<String> wrapperExclusions,
                final Set<String> toleratedRedirects) {
            this.rules = rules;
            this.substitutionRules = substitutionRules == null ? this : substitutionRules;
            this.wrapperExclusions = wrapperExclusions;
            this.toleratedRedirects = toleratedRedirects;
        }

        /** Compiles {@code CommandPermissionConfiguration}s into {@code CompiledRule}s without building a {@code Compiled}. */
        private static List<CompiledRule> rawCompile(final List<CommandPermissionConfiguration> configuration) {
            final var compiledRules = new ArrayList<CompiledRule>();
            if (configuration != null) {
                for (final CommandPermissionConfiguration rule : configuration) {
                    if (rule == null || rule.matcher() == null || rule.matcher().commandStart() == null) {
                        continue;
                    }
                    final var commandStart = rule.matcher().commandStart().normalizedOptions();
                    if (commandStart.isEmpty()) {
                        continue;
                    }
                    compiledRules.add(new CompiledRule(
                            commandStart,
                            compileExcludes(rule.matcher().excludeOptions()),
                            rule.plan(),
                            rule.defaultMode(),
                            rule.matcher().arguments(),
                            rule.matcher().ignoreCoverage()));
                }
            }
            return List.copyOf(compiledRules);
        }

        /**
         * @param agentMode the active agent mode, selecting the {@code plan} or {@code default} value of each rule.
         * @param command the raw bash command.
         * @return whether every segment of the command is auto-allowed by a rule resolving to {@code all}/{@code yolo},
         * plus the arity-style command prefix (matched rule {@code commandStart}), if applicable.
         */
        public Evaluation evaluate(final AgentMode agentMode, final String command) {
            return evaluateDeep(agentMode, command, 0);
        }

        private Evaluation evaluateDeep(final AgentMode agentMode, final String command, final int depth) {
            if (command == null || command.isBlank()) {
                return new Evaluation(true, null, null, null);
            }
            if (depth >= MAX_SUBSTITUTION_DEPTH) {
                return new Evaluation(false, null, command, Cause.REDIRECT_OR_SUBSTITUTION);
            }
            final var masked = mask(command);
            final var segments = tokenize(masked.text());
            var allowed = true;
            var matchedSegments = 0;
            var matchedStart = (String) null;
            String deniedSegment = null;
            Cause deniedCause = null;
            for (final var segment : segments) {
                final var decision = evaluateSegment(segment, agentMode, masked, depth);
                if (!decision.allowed()) {
                    allowed = false;
                    if (deniedSegment == null) {
                        deniedSegment = renderSegment(segment, masked);
                        deniedCause = decision.cause();
                    }
                }
                if (decision.matchedStart() != null) {
                    matchedSegments++;
                    if (matchedStart == null) {
                        matchedStart = decision.matchedStart();
                    }
                }
            }
            // the fine grained prefix is only meaningful for plain single segment commands: a compound
            // command approved once must not silently unlock its other segments
            return new Evaluation(
                    allowed,
                    segments.size() == 1 && matchedSegments == 1 ? matchedStart : null,
                    deniedSegment,
                    deniedCause);
        }

        /**
         * Render a normalized command for reporting and policy patterns, restoring substitution text.
         */
        private String renderSegment(final Segment segment, final MaskedCommand masked) {
            return render(
                    commandView(withoutToleratedRedirects(segment.tokens())).tokens(), masked);
        }

        private static String render(final List<Token> tokens, final MaskedCommand masked) {
            return String.join(
                    " ", tokens.stream().map(t -> expand(t.text(), masked)).toList());
        }

        private static CommandView commandView(final List<Token> tokens) {
            final var start = structuralPrefixLength(tokens);
            var i = start;
            while (i < tokens.size() && tokens.get(i).assignment()) {
                i++;
            }
            return new CommandView(tokens.subList(i, tokens.size()), i != start);
        }

        private record CommandView(List<Token> tokens, boolean environment) {}

        /**
         * Command segments (quote aware, operators stripped) as normalized text, for allow/deny pattern
         * matching: tolerated redirects, control keywords and env assignments are stripped the same way
         * as during evaluation, so deny/allow entries match the real command of each segment.
         */
        public List<String> segments(final String command) {
            if (command == null || command.isBlank()) {
                return List.of();
            }
            final var masked = mask(command);
            final var segments = new ArrayList<String>();
            for (final var segment : tokenize(masked.text())) {
                final var text = renderSegment(segment, masked);
                if (!text.isEmpty()) {
                    segments.add(text);
                }
            }
            return segments;
        }

        /** Include statically visible nested commands for deny matching, never for allow matching. */
        List<String> denySegments(final String command) {
            final var segments = new ArrayList<String>();
            collectDenySegments(command, segments, 0);
            return segments;
        }

        private void collectDenySegments(final String command, final List<String> segments, final int depth) {
            if (depth >= MAX_SUBSTITUTION_DEPTH) {
                return;
            }
            final var masked = mask(command);
            for (final var segment : tokenize(masked.text())) {
                final var view = commandView(withoutToleratedRedirects(segment.tokens()));
                if (!view.tokens().isEmpty()) {
                    segments.add(render(view.tokens(), masked));
                }
                for (final var rule : rules) {
                    if (rule.delegates()) {
                        final var index = rule.match(view);
                        if (index >= 0) {
                            segments.add(render(
                                    view.tokens().subList(index, view.tokens().size()), masked));
                        }
                    }
                }
            }
            for (final var substitution : masked.substitutions()) {
                substitutionRules.collectDenySegments(substitution, segments, depth + 1);
            }
        }

        private List<Token> withoutToleratedRedirects(final List<Token> tokens) {
            final var effective = new ArrayList<Token>(tokens.size());
            for (final var token : tokens) {
                if (!token.redirect() || !toleratedRedirects.contains(token.text())) {
                    effective.add(token);
                }
            }
            return effective;
        }

        /** Exploration keys use the same matcher, ignoring a trailing redirection on legacy rules. */
        public List<String> coverageKeys(final String command) {
            if (command == null || command.isBlank()) {
                return List.of();
            }
            final var masked = mask(command);
            final var keys = new ArrayList<String>();
            for (final var segment : tokenize(masked.text())) {
                final var view = commandView(withoutToleratedRedirects(segment.tokens()));
                final var tokens = view.tokens();
                if (tokens.isEmpty() || excludedWrapper(tokens.getFirst())) {
                    continue;
                }
                var end = 0;
                while (end < tokens.size()
                        && !tokens.get(end).redirect()
                        && !tokens.get(end).substitution()) {
                    end++;
                }
                final var candidate = new CommandView(tokens.subList(0, end), view.environment());
                final var best = bestMatch(candidate, end == tokens.size());
                if (best == null || best.ignoreCoverage()) {
                    continue;
                }
                final var last = candidate.tokens().getLast().text();
                keys.add(best.prefix() + ":" + last.substring(last.lastIndexOf(':') + 1));
            }
            return keys;
        }

        /** Best direct rule for one raw segment. Never reparse rendered arguments. */
        public String rulePrefixFor(final String segment) {
            if (segment == null || segment.isBlank()) {
                return null;
            }
            final var masked = mask(segment);
            final var segments = tokenize(masked.text());
            if (segments.size() != 1) {
                return null;
            }
            final var view =
                    commandView(withoutToleratedRedirects(segments.getFirst().tokens()));
            if (unsafe(view.tokens())) {
                return null;
            }
            final var best = bestMatch(view, true);
            return best == null ? null : best.prefix();
        }

        record GrantSegment(List<String> tokens, String prefix) {}

        /** Null indicates that only the exact original invocation may be granted. */
        List<GrantSegment> grantSegments(final String command) {
            final var masked = mask(command);
            final var result = new ArrayList<GrantSegment>();
            if (!masked.substitutions().isEmpty()) {
                return null;
            }
            for (final var segment : tokenize(masked.text())) {
                final var view = commandView(withoutToleratedRedirects(segment.tokens()));
                final var tokens = view.tokens();
                if (tokens.isEmpty()) {
                    continue;
                }
                if (unsafe(tokens)
                        || excludedWrapper(tokens.getFirst())
                        || tokens.getFirst().text().startsWith("=")
                        || rules.stream()
                                .anyMatch(r ->
                                        (r.arguments() != null || !r.excludes().isEmpty()) && r.startsWith(tokens))) {
                    return null;
                }
                final var best = bestMatch(view, true);
                result.add(new GrantSegment(texts(tokens), best == null ? null : best.prefix()));
            }
            return result;
        }

        private CompiledRule bestMatch(final CommandView view, final boolean complete) {
            CompiledRule best = null;
            for (final var rule : rules) {
                if (!rule.delegates()
                        && (complete || rule.arguments() == null)
                        && rule.match(view) >= 0
                        && (best == null
                                || rule.commandStart().size()
                                        > best.commandStart().size())) {
                    best = rule;
                }
            }
            return best;
        }

        private record SegmentDecision(boolean allowed, String matchedStart, Cause cause) {}

        private SegmentDecision evaluateSegment(
                final Segment segment, final AgentMode agentMode, final MaskedCommand masked, final int depth) {
            final var effective = withoutToleratedRedirects(segment.tokens());
            if (unsafe(effective)) {
                return new SegmentDecision(false, null, Cause.REDIRECT_OR_SUBSTITUTION);
            }
            final var structural = structuralPrefixLength(effective);
            if (structural > 0 && "for".equals(effective.getFirst().text())) {
                return evaluateForSegment(effective, structural, agentMode, masked, depth);
            }
            final var view = commandView(effective);
            if (!view.tokens().isEmpty()) {
                final var decision = evaluateCommand(view, agentMode, false);
                if (!decision.allowed()) {
                    return decision;
                }
                final var verified = verifyPlaceholders(effective, agentMode, masked, depth);
                return verified.allowed() ? decision : verified;
            }
            return verifyPlaceholders(effective, agentMode, masked, depth);
        }

        /**
         * {@code for NAME [in] LIST} body opener: NAME is a plain loop variable and {@code in} is syntax,
         * only the iteration LIST is command-line material - literal words, globs and verified $().
         */
        private SegmentDecision evaluateForSegment(
                final List<Token> tokens,
                final int start,
                final AgentMode agentMode,
                final MaskedCommand masked,
                final int depth) {
            var idx = start;
            if (idx < tokens.size()) {
                idx++; // loop variable name
            }
            if (idx < tokens.size() && "in".equals(tokens.get(idx).text())) {
                idx++;
            }
            return verifyPlaceholders(new ArrayList<>(tokens.subList(idx, tokens.size())), agentMode, masked, depth);
        }

        /**
         * Verify each standalone or embedded substitution against the configured recursion policy.
         * Malformed references or unverified inner commands fall back to the gate.
         */
        private SegmentDecision verifyPlaceholders(
                final List<Token> tokens, final AgentMode agentMode, final MaskedCommand masked, final int depth) {
            for (final var token : tokens) {
                final var ref = placeholderRef(token.text());
                if (ref.kind() == PlaceholderKind.NONE) {
                    continue;
                }
                for (final var index : tokenPlaceholderIndices(token.text(), masked)) {
                    if (index < 0) {
                        return new SegmentDecision(false, null, Cause.REDIRECT_OR_SUBSTITUTION);
                    }
                    final var inner = substitutionRules.evaluateDeep(
                            agentMode, masked.substitutions().get(index), depth + 1);
                    if (!inner.allowed()) {
                        return new SegmentDecision(
                                false,
                                null,
                                inner.deniedCause() != null ? inner.deniedCause() : Cause.REDIRECT_OR_SUBSTITUTION);
                    }
                }
            }
            return new SegmentDecision(true, null, null);
        }

        /**
         * The substitution indices referenced by a token, in scan order. A {@code PURE} placeholder is a
         * single index; a {@code GLUED} token may reference several (eg. {@code "x$(a)y$(b)z"}). Returns an
         * empty list for {@code NONE}, and throws-free fails closed on a malformed or out-of-range reference
         * by returning a single {@code -1}, which callers treat as unverifiable (gated).
         */
        private static List<Integer> tokenPlaceholderIndices(final String token, final MaskedCommand masked) {
            final var ref = placeholderRef(token);
            final int count = masked.substitutions().size();
            if (ref.kind() == PlaceholderKind.NONE) {
                return List.of();
            }
            if (ref.kind() == PlaceholderKind.PURE) {
                return ref.index() < 0 || ref.index() >= count ? List.of(-1) : List.of(ref.index());
            }
            final var indices = new ArrayList<Integer>(1);
            for (var i = 0; ; ) {
                final var at = token.indexOf(SUBSTITUTION_PREFIX, i);
                if (at < 0) {
                    break;
                }
                var end = at + SUBSTITUTION_PREFIX.length();
                while (end < token.length() && token.charAt(end) >= '0' && token.charAt(end) <= '9') {
                    end++;
                }
                if (end == at + SUBSTITUTION_PREFIX.length()) {
                    return List.of(-1); // dangling prefix, not a numeric placeholder: unverifiable
                }
                final var index = substitutionIndex(token.substring(at, end));
                if (index < 0 || index >= count) {
                    return List.of(-1); // out of range: unverifiable
                }
                indices.add(index);
                i = end;
            }
            return indices.isEmpty() ? List.of(-1) : indices;
        }

        private static int structuralPrefixLength(final List<Token> tokens) {
            var count = 0;
            while (count < tokens.size()
                    && !tokens.get(count).quoted()
                    && STRUCTURAL_HEAD.contains(tokens.get(count).text())) {
                count++;
            }
            return count;
        }

        private static List<String> texts(final List<Token> tokens) {
            return tokens.stream().map(Token::text).toList();
        }

        private static boolean unsafe(final List<Token> tokens) {
            return tokens.stream().anyMatch(t -> t.redirect() || t.substitution());
        }

        private boolean excludedWrapper(final Token head) {
            final var value = head.text();
            return wrapperExclusions.contains(value.substring(value.lastIndexOf('/') + 1));
        }

        private SegmentDecision evaluateCommand(
                final CommandView view, final AgentMode agentMode, final boolean delegated) {
            var allowed = false;
            CompiledRule best = null;
            for (final var rule : rules) {
                // The delegated process receives unseen arguments; we cannot verify constraints on its complete argv.
                if (delegated && (rule.arguments() != null || !rule.excludes().isEmpty() || rule.ignoreCoverage())) {
                    continue;
                }
                final var match = rule.match(view);
                if (match < 0) {
                    continue;
                }
                if (rule.delegates()) {
                    final var target =
                            view.tokens().subList(match, view.tokens().size());
                    if (excludedWrapper(target.getFirst())
                            || !evaluateCommand(new CommandView(target, false), agentMode, true)
                                    .allowed()) {
                        continue;
                    }
                }
                if (best == null
                        || rule.commandStart().size() > best.commandStart().size()) {
                    best = rule;
                }
                allowed |= rule.resolve(agentMode) == PermissionMode.YOLO;
            }
            final var prefix = best == null || best.ignoreCoverage() || best.delegates() ? null : best.prefix();
            return new SegmentDecision(
                    allowed, prefix, allowed ? null : (best == null ? Cause.NO_MATCH : Cause.NOT_YOLO));
        }

        private static boolean literal(final Token token) {
            return !token.expansion()
                    && !token.redirect()
                    && !token.substitution()
                    && !token.text().contains(SUBSTITUTION_PREFIX);
        }

        // ------------------------------------------------------------------
        // quote aware tokenizer with operator segmentation
        // ------------------------------------------------------------------

        private record Token(
                String text,
                boolean redirect,
                boolean substitution,
                boolean expansion,
                boolean quoted,
                boolean assignment) {}

        private record Segment(List<Token> tokens) {}

        private static final class TokenBuilder {
            private final StringBuilder text = new StringBuilder();
            private boolean started;
            private boolean redirect;
            private boolean substitution;
            private boolean expansion;
            private boolean quoted;
            private boolean assignment;

            void appendUnquoted(final char c) {
                if (c == '=' && !quoted && !expansion && !assignment) {
                    final var name = text.toString();
                    assignment = !name.contains(SUBSTITUTION_PREFIX) && isEnvAssignment(name + c);
                }
                append(c);
            }

            void append(final char c) {
                text.append(c);
                started = true;
            }

            void markRedirect() {
                redirect = true;
                started = true;
            }

            void markSubstitution() {
                substitution = true;
                started = true;
            }

            boolean endsWithRedirect() {
                return text.length() > 0
                        && (text.charAt(text.length() - 1) == '>' || text.charAt(text.length() - 1) == '<');
            }

            Token build() {
                final var token = new Token(text.toString(), redirect, substitution, expansion, quoted, assignment);
                reset();
                return token;
            }

            void reset() {
                text.setLength(0);
                started = false;
                redirect = false;
                substitution = false;
                expansion = false;
                quoted = false;
                assignment = false;
            }
        }

        private static List<Segment> tokenize(final String raw) {
            final var segments = new ArrayList<Segment>();
            var tokens = new ArrayList<Token>();
            final var builder = new TokenBuilder();
            var continuation = false; // the previous separator (|, ||, &&) expects the command to continue
            final var length = raw.length();
            for (var i = 0; i < length; i++) {
                final var c = raw.charAt(i);
                if (c == ' ' || c == '\t') {
                    if (builder.started) {
                        tokens.add(builder.build());
                    }
                    continue;
                }
                if (c == '\n') {
                    if (continuation && tokens.isEmpty() && !builder.started) {
                        continue; // the pipeline continues on the next line
                    }
                    if (builder.started) {
                        tokens.add(builder.build());
                    }
                    if (!tokens.isEmpty()) {
                        segments.add(new Segment(tokens));
                        tokens = new ArrayList<>();
                    }
                    continuation = false;
                    continue;
                }
                if (c == ';' || c == '&' || c == '|') {
                    if (c == '&' && builder.endsWithRedirect()) {
                        builder.append(c); // fd manipulation such as 2>&1 stays part of the redirect token
                        builder.markRedirect();
                        continue;
                    }
                    if (builder.started) {
                        tokens.add(builder.build());
                    }
                    if (!tokens.isEmpty()) {
                        segments.add(new Segment(tokens));
                        tokens = new ArrayList<>();
                    }
                    if (c == '|') {
                        continuation = true;
                    } else if (c == '&' && i + 1 < length && raw.charAt(i + 1) == '&') {
                        i++;
                        continuation = true;
                    } else {
                        continuation = false;
                    }
                    continue;
                }
                if (c == '\'') { // literal until the closing quote
                    builder.quoted = true;
                    builder.started = true;
                    for (i = i + 1; i < length && raw.charAt(i) != '\''; i++) {
                        builder.append(raw.charAt(i));
                    }
                    if (i == length) {
                        builder.markSubstitution();
                    }
                    continue;
                }
                if (c == '"') { // $() and backticks are live, backslash escapes
                    builder.quoted = true;
                    builder.started = true;
                    for (i = i + 1; i < length && raw.charAt(i) != '"'; i++) {
                        final var d = raw.charAt(i);
                        if (d == '\\' && i + 1 < length) {
                            final var next = raw.charAt(i + 1);
                            if (next == '\n') {
                                i++;
                                continue;
                            }
                            if (next == '$' || next == '`' || next == '"' || next == '\\') {
                                builder.append(raw.charAt(++i));
                                continue;
                            }
                        }
                        if (d == '`' || (d == '$' && i + 1 < length && raw.charAt(i + 1) == '(')) {
                            builder.markSubstitution();
                        }
                        if (d == '$') {
                            builder.expansion = true;
                        }
                        builder.append(d);
                    }
                    if (i == length) {
                        builder.markSubstitution();
                    }
                    continue;
                }
                if (c == '\\') {
                    if (i + 1 < length) {
                        final var next = raw.charAt(i + 1);
                        if (next == '\n') {
                            i++; // consume the newline too: the line continues without a separator
                            continue;
                        }
                        builder.quoted = true;
                        builder.append(next);
                        i++;
                    } else {
                        builder.markSubstitution();
                    }
                    continue;
                }
                if (c == '>' || c == '<') {
                    builder.append(c);
                    builder.markRedirect();
                    continue;
                }
                if (c == '$') {
                    builder.expansion = true;
                    if (i + 1 < length && raw.charAt(i + 1) == '(') {
                        builder.markSubstitution();
                        builder.append('$');
                        builder.append('(');
                        i++;
                    } else {
                        builder.append(c);
                    }
                    continue;
                }
                if (c == '`') {
                    builder.markSubstitution();
                    builder.append(c);
                    continue;
                }
                if (c == '*' || c == '?' || c == '[' || c == '{' || c == '~' || c == '#' || c == '(' || c == ')'
                        || c == '}') {
                    builder.expansion = true;
                }
                builder.appendUnquoted(c);
            }
            if (builder.started) {
                tokens.add(builder.build());
            }
            if (!tokens.isEmpty()) {
                segments.add(new Segment(tokens));
            }
            return segments;
        }

        private static boolean isEnvAssignment(final String token) {
            if (token.isEmpty() || !identifierStart(token.charAt(0))) {
                return false;
            }
            for (var i = 1; i < token.length(); i++) {
                final var c = token.charAt(i);
                if (c == '=') {
                    return true;
                }
                if (!identifierStart(c) && (c < '0' || c > '9')) {
                    return false;
                }
            }
            return false;
        }

        private static boolean identifierStart(final char c) {
            return c == '_' || c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z';
        }

        // ------------------------------------------------------------------
        // command substitution masking ($( ... ) and $(( ... )))
        // ------------------------------------------------------------------

        private record MaskedCommand(String text, List<String> substitutions) {}

        private enum PlaceholderKind {
            NONE,
            PURE,
            GLUED
        }

        private record PlaceholderRef(PlaceholderKind kind, int index) {}

        /**
         * Replaces every balanced command substitution {@code $( ... )} with a {@code YCA_SUB_<n>} placeholder
         * (the captured command is stored for recursive verification) and every arithmetic expansion
         * {@code $(( ... ))} with an expansion marker. Single quoted content is
         * left untouched (no substitution happens there) while double quoted content is masked the same way
         * (substitutions are live inside). Unbalanced {@code $(} is left raw and fails closed in the tokenizer.
         */
        private static MaskedCommand mask(final String raw) {
            final var sb = new StringBuilder(raw.length());
            final var substitutions = new ArrayList<String>();
            maskInto(raw, 0, raw.length(), sb, substitutions);
            return new MaskedCommand(sb.toString(), substitutions);
        }

        private static void maskInto(
                final String raw,
                final int from,
                final int to,
                final StringBuilder out,
                final List<String> substitutions) {
            var i = from;
            while (i < to) {
                final var c = raw.charAt(i);
                if (c == '\'') { // single quotes: everything inside is literal, $() included
                    var end = i + 1;
                    while (end < to && raw.charAt(end) != '\'') {
                        end++;
                    }
                    out.append(raw, i, Math.min(end + 1, to));
                    i = end + 1;
                    continue;
                }
                if (c == '"') { // double quotes: $() and $(( )) are live, backslash escapes
                    out.append(c);
                    i++;
                    while (i < to) {
                        final var d = raw.charAt(i);
                        if (d == '\\' && i + 1 < to) {
                            out.append(d).append(raw.charAt(i + 1));
                            i += 2;
                            continue;
                        }
                        if (d == '"') {
                            out.append(d);
                            i++;
                            break;
                        }
                        if (d == '$' && i + 1 < to && raw.charAt(i + 1) == '(') {
                            i = captureGroup(raw, i + 1, to, out, substitutions);
                            continue;
                        }
                        out.append(d);
                        i++;
                    }
                    continue;
                }
                if (c == '\\') {
                    out.append(c);
                    if (i + 1 < to) {
                        out.append(raw.charAt(i + 1));
                        i++;
                    }
                    i++;
                    continue;
                }
                if (c == '$' && i + 1 < to && raw.charAt(i + 1) == '(') {
                    i = captureGroup(raw, i + 1, to, out, substitutions);
                    continue;
                }
                out.append(c);
                i++;
            }
        }

        /**
         * Captures the group opened by {@code $(} at {@code openParen}: command substitutions become
         * {@code YCA_SUB_<n>} placeholders, arithmetic {@code $(( ... ))} becomes an expansion marker.
         * Returns the index just past the group, or {@code openParen + 1} when unbalanced so the raw
         * {@code $(} stays in place and is rejected by the tokenizer (fail closed).
         */
        private static int captureGroup(
                final String raw,
                final int openParen,
                final int to,
                final StringBuilder out,
                final List<String> substitutions) {
            final var arithmetic = openParen + 1 < to && raw.charAt(openParen + 1) == '(';
            final var end = findGroupEnd(raw, openParen, to);
            if (end < 0) {
                out.append('$').append('(');
                return openParen + 1;
            }
            if (arithmetic) {
                out.append("${0}");
                final var expression = raw.substring(openParen + 2, end);
                if (expression.contains("$") || expression.contains("`") || expression.contains("[")) {
                    out.append('`'); // the tokenizer gates arithmetic with potentially executable expansions
                }
            } else {
                substitutions.add(raw.substring(openParen + 1, end));
                out.append(SUBSTITUTION_PREFIX).append(substitutions.size() - 1);
            }
            return end + 1;
        }

        /**
         * Finds the {@code )} balancing the paren at {@code openParen}, ignoring quoted and escaped parens
         * while still counting the parens of nested substitutions. Returns -1 when the group is unbalanced.
         */
        private static int findGroupEnd(final String raw, final int openParen, final int to) {
            var depth = 1;
            var i = openParen + 1;
            while (i < to) {
                final var c = raw.charAt(i);
                if (c == '\\') {
                    i += 2;
                    continue;
                }
                if (c == '\'') {
                    i = skipSingleQuoted(raw, i, to);
                    continue;
                }
                if (c == '"') {
                    i = skipDoubleQuoted(raw, i, to);
                    continue;
                }
                if (c == '(') {
                    depth++;
                } else if (c == ')') {
                    depth--;
                    if (depth == 0) {
                        return i;
                    }
                }
                i++;
            }
            return -1;
        }

        private static int skipSingleQuoted(final String raw, final int open, final int to) {
            var i = open + 1;
            while (i < to && raw.charAt(i) != '\'') {
                i++;
            }
            return i < to ? i + 1 : to;
        }

        /** Skips a double quoted section while still counting the parens of nested live $() groups. */
        private static int skipDoubleQuoted(final String raw, final int open, final int to) {
            var i = open + 1;
            while (i < to) {
                final var c = raw.charAt(i);
                if (c == '\\') {
                    i += 2;
                    continue;
                }
                if (c == '"') {
                    return i + 1;
                }
                if (c == '$' && i + 1 < to && raw.charAt(i + 1) == '(') {
                    final var end = findGroupEnd(raw, i + 1, to);
                    if (end < 0) {
                        return to; // unbalanced: nothing sensible to do, bail out
                    }
                    i = end + 1;
                    continue;
                }
                i++;
            }
            return to;
        }

        /** Parses the numeric index of a pure {@code YCA_SUB_<n>} placeholder, or -1 when not one. */
        private static int substitutionIndex(final String token) {
            if (!token.startsWith(SUBSTITUTION_PREFIX)) {
                return -1;
            }
            final var number = token.substring(SUBSTITUTION_PREFIX.length());
            if (number.isEmpty()) {
                return -1;
            }
            for (var i = 0; i < number.length(); i++) {
                if (number.charAt(i) < '0' || number.charAt(i) > '9') {
                    return -1;
                }
            }
            try {
                return Integer.parseInt(number);
            } catch (final NumberFormatException ignored) {
                return -1;
            }
        }

        /**
         * Classifies a token relative to the substitution placeholders: {@code PURE} when the whole token
         * (the value part for env assignments) is a placeholder, {@code GLUED} when a placeholder is mixed
         * with other literal text (verified recursively by {@link #verifyPlaceholders(List, AgentMode, MaskedCommand, int)}),
         * {@code NONE} otherwise.
         */
        private static PlaceholderRef placeholderRef(final String token) {
            var candidate = token;
            if (isEnvAssignment(token)) {
                candidate = token.substring(token.indexOf('=') + 1);
            }
            final var index = substitutionIndex(candidate);
            if (index >= 0) {
                return new PlaceholderRef(PlaceholderKind.PURE, index);
            }
            if (token.contains(SUBSTITUTION_PREFIX) || candidate.contains(SUBSTITUTION_PREFIX)) {
                return new PlaceholderRef(PlaceholderKind.GLUED, -1);
            }
            return new PlaceholderRef(PlaceholderKind.NONE, -1);
        }

        /** Replaces placeholders in a token by their original {@code $( ... )} text (denials and deny matching). */
        private static String expand(final String token, final MaskedCommand masked) {
            final var ref = placeholderRef(token);
            if (ref.kind() == PlaceholderKind.GLUED) {
                var expanded = token;
                for (var i = 0; i < masked.substitutions().size(); i++) {
                    expanded = expanded.replace(
                            SUBSTITUTION_PREFIX + i,
                            "$(" + masked.substitutions().get(i) + ")");
                }
                return expanded;
            }
            if (ref.kind() != PlaceholderKind.PURE
                    || ref.index() >= masked.substitutions().size()) {
                return token;
            }
            final var replacement = "$(" + masked.substitutions().get(ref.index()) + ")";
            if (isEnvAssignment(token)) {
                return token.substring(0, token.indexOf('=') + 1) + replacement;
            }
            return replacement;
        }
    }

    // ------------------------------------------------------------------
    // compiled rule model
    // ------------------------------------------------------------------

    private record Excludes(Set<String> exact, List<String> longOptions, List<List<String>> sequences) {

        boolean isEmpty() {
            return exact.isEmpty() && longOptions.isEmpty() && sequences.isEmpty();
        }

        boolean anyMatch(final List<String> tokens) {
            for (final var token : tokens) {
                if (exact.contains(token)) {
                    return true;
                }
                // Short options can be clustered or have an attached argument.
                if (token.length() > 2 && token.startsWith("-") && !token.startsWith("--")) {
                    for (final var option : exact) {
                        if (option.length() == 2 && option.startsWith("-") && token.contains(option.substring(1))) {
                            return true;
                        }
                    }
                }
                for (final var option : longOptions) {
                    if (token.equals(option) || token.startsWith(option + "=")) {
                        return true;
                    }
                }
            }
            for (final var sequence : sequences) {
                if (containsConsecutive(tokens, sequence)) {
                    return true;
                }
            }
            return false;
        }
    }

    private record CompiledRule(
            List<String> commandStart,
            Excludes excludes,
            PermissionMode plan,
            PermissionMode defaultMode,
            CommandArgumentsConfiguration arguments,
            boolean ignoreCoverage) {

        PermissionMode resolve(final AgentMode agentMode) {
            if (agentMode == AgentMode.PLAN) {
                return plan != null ? plan : defaultMode;
            }
            return defaultMode != null ? defaultMode : plan;
        }

        String prefix() {
            return String.join(" ", commandStart);
        }

        boolean delegates() {
            return arguments != null && arguments.delegate();
        }

        boolean startsWith(final List<Compiled.Token> tokens) {
            if (commandStart.size() > tokens.size()) {
                return false;
            }
            for (var i = 0; i < commandStart.size(); i++) {
                if (!commandStart.get(i).equals(tokens.get(i).text())) {
                    return false;
                }
            }
            return true;
        }

        /** Returns the index of the delegated command (or end of a direct match), or -1. */
        int match(final Compiled.CommandView view) {
            final var tokens = view.tokens();
            if (!startsWith(tokens) || (!excludes.isEmpty() && excludes.anyMatch(Compiled.texts(tokens)))) {
                return -1;
            }
            if (arguments == null) {
                return tokens.size();
            }
            if (view.environment() || !tokens.stream().allMatch(Compiled::literal)) {
                return -1;
            }
            final var flags = arguments.flags();
            final var values = arguments.valueOptions();
            var hasValue = false;
            for (var i = commandStart.size(); i < tokens.size(); i++) {
                final var text = tokens.get(i).text();
                if ("--".equals(text)) {
                    return delegates() ? (i + 1 < tokens.size() ? i + 1 : -1) : (hasValue ? tokens.size() : -1);
                }
                if (!text.startsWith("-")) {
                    if (delegates()) {
                        return text.isEmpty() ? -1 : i;
                    }
                    // A single bare operand is permitted, but cannot be mixed with value options.
                    return !hasValue
                                    && (i + 1 == tokens.size()
                                            || "--".equals(tokens.get(i + 1).text()))
                            ? tokens.size()
                            : -1;
                }
                if (flags.contains(text)) {
                    continue;
                }
                if (values.contains(text)) {
                    if (++i == tokens.size()) {
                        return -1;
                    }
                    hasValue = true;
                    continue;
                }
                if (!delegates() || !attachedValue(text, values)) {
                    return -1;
                }
            }
            return !delegates() && hasValue ? tokens.size() : -1;
        }

        private boolean attachedValue(final String token, final List<String> values) {
            for (final var option : values) {
                if (option.startsWith("--")
                        ? token.startsWith(option + "=")
                        : option.length() == 2 && token.length() > 2 && token.startsWith(option)) {
                    return true;
                }
            }
            return false;
        }
    }

    private static boolean containsConsecutive(final List<String> tokens, final List<String> sequence) {
        for (var i = 0; i + sequence.size() <= tokens.size(); i++) {
            var matches = true;
            for (var j = 0; j < sequence.size(); j++) {
                if (!sequence.get(j).equals(tokens.get(i + j))) {
                    matches = false;
                    break;
                }
            }
            if (matches) {
                return true;
            }
        }
        return false;
    }
}
