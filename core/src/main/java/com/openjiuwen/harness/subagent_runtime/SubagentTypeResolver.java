/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.subagent_runtime;

import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.DeepAgentConfig;
import com.openjiuwen.harness.subagents.SubAgentConfig;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Deterministic normalization for model-provided subagent type names.
 *
 * <p>Mirrors {@code openjiuwen/harness/subagent_type.py}. {@code subagent_type} is free-form text
 * produced by the model, so small models frequently emit a mechanically equivalent spelling
 * (underscore instead of hyphen, a Unicode dash, different case, surrounding whitespace). This
 * class resolves those variants to an already registered name without weakening the delegation
 * allow-list.</p>
 *
 * <p>Matching order intentionally puts {@link #legacyMatches} first: it reproduces the historical
 * Java behaviour ({@code equalsIgnoreCase} plus the six built-in aliases) so existing call sites
 * resolve exactly as before. That is slightly more permissive than Python, which compares exact
 * names before falling back to canonical keys.</p>
 *
 * @since 0.1.19
 */
public final class SubagentTypeResolver {

    private static final Pattern SEPARATORS = Pattern.compile("[\\s_\\-]+", Pattern.UNICODE_CHARACTER_CLASS);

    private static final char ASCII_HYPHEN = '-';
    private static final char ASCII_SPACE = ' ';
    private static final char SOFT_HYPHEN = '\u00ad';
    private static final char NO_BREAK_SPACE = '\u00a0';

    private SubagentTypeResolver() {
    }

    /**
     * Normalizes Unicode dash and space variants plus surrounding whitespace.
     *
     * <p>The separator style is preserved so callers can still attempt an exact match first. The
     * eight dash code points collapse to {@code -}, the invisible soft hyphen is dropped and the
     * no-break space becomes a plain space.</p>
     *
     * @param value raw value, may be {@code null} or any type
     * @return normalized text, never {@code null}
     */
    public static String normalizeSubagentType(Object value) {
        if (value == null) {
            return "";
        }
        String text = value instanceof String raw ? raw : String.valueOf(value);
        if (text.isEmpty()) {
            return "";
        }
        StringBuilder builder = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char current = text.charAt(i);
            if (isDashVariant(current)) {
                builder.append(ASCII_HYPHEN);
            } else if (current == NO_BREAK_SPACE) {
                builder.append(ASCII_SPACE);
            } else if (current == SOFT_HYPHEN) {
                continue;
            } else {
                builder.append(current);
            }
        }
        return builder.toString().strip();
    }

    /**
     * Returns a case- and separator-insensitive key for a subagent name.
     *
     * @param value raw value, may be {@code null}
     * @return canonical key, empty when the value carries no name characters
     */
    public static String canonicalSubagentKey(Object value) {
        String normalized = normalizeSubagentType(value);
        if (normalized.isEmpty()) {
            return "";
        }
        return SEPARATORS.matcher(normalized).replaceAll("").toLowerCase(Locale.ROOT);
    }

    /**
     * Returns the registered name of a subagent spec.
     *
     * <p>Only real strings count: a spec whose card name is missing yields an empty string so it
     * never leaks into session ids or tool arguments, and never joins an allowed-name set.</p>
     *
     * @param spec {@link SubAgentConfig}, legacy {@code DeepAgentConfig.SubAgentConfig} or
     *             {@link DeepAgent}, may be {@code null}
     * @return registered name, or an empty string when the spec declares none
     */
    public static String registeredSubagentName(Object spec) {
        if (spec instanceof SubAgentConfig configured) {
            return cardName(configured.getAgentCard() == null ? null : configured.getAgentCard().getName());
        }
        if (spec instanceof DeepAgentConfig.SubAgentConfig legacy) {
            return cardName(legacy.getName());
        }
        if (spec instanceof DeepAgent agent) {
            return cardName(agent.getCard() == null ? null : agent.getCard().getName());
        }
        return "";
    }

    /**
     * Reproduces the historical Java matching rule.
     *
     * @param registeredName name declared by a registered spec
     * @param requested name requested by the model
     * @return {@code true} on a case-insensitive exact match or one of the six built-in aliases
     */
    public static boolean legacyMatches(String registeredName, String requested) {
        if (registeredName == null || requested == null) {
            return false;
        }
        if (registeredName.equalsIgnoreCase(requested)) {
            return true;
        }
        return switch (requested) {
            case "code" -> "code_agent".equalsIgnoreCase(registeredName);
            case "explore" -> "explore_agent".equalsIgnoreCase(registeredName);
            case "plan" -> "plan_agent".equalsIgnoreCase(registeredName);
            case "research" -> "research_agent".equalsIgnoreCase(registeredName);
            case "verification" -> "verification_agent".equalsIgnoreCase(registeredName);
            case "browser" -> "browser_agent".equalsIgnoreCase(registeredName);
            default -> false;
        };
    }

    /**
     * Finds the single candidate a requested name refers to.
     *
     * <p>Three layers, in order: {@link #legacyMatches}, an exact match against the normalized
     * request, and finally a unique canonical key match. An ambiguous canonical match returns
     * {@code null} so the caller keeps its original "not found" error path.</p>
     *
     * @param candidates registered candidates in declaration order
     * @param requested name requested by the model
     * @return the matched candidate, or {@code null} when nothing matches unambiguously
     */
    public static Candidate findCandidate(List<Candidate> candidates, Object requested) {
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        String normalized = normalizeSubagentType(requested);
        if (normalized.isEmpty()) {
            return null;
        }
        for (Candidate candidate : candidates) {
            if (legacyMatches(candidate.registeredName(), normalized)) {
                return candidate;
            }
        }
        for (Candidate candidate : candidates) {
            if (normalized.equals(candidate.registeredName())) {
                return candidate;
            }
        }
        String key = canonicalSubagentKey(normalized);
        if (key.isEmpty()) {
            return null;
        }
        Candidate match = null;
        for (Candidate candidate : candidates) {
            String name = candidate.registeredName();
            if (name == null || name.isEmpty()) {
                continue;
            }
            if (!key.equals(canonicalSubagentKey(name))) {
                continue;
            }
            if (match != null) {
                return null;
            }
            match = candidate;
        }
        return match;
    }

    /**
     * Resolves a model-provided type to a registered, allowed name.
     *
     * <p>Resolution order: a match through the parent agent's own subagent registry first, then a
     * unique canonical match inside {@code allowedSubagentTypes} when the registry cannot resolve
     * the name (mock or host-adapter parents). When no unique match exists the normalized input is
     * returned unchanged so the caller keeps its own "not found / not allowed" error path.</p>
     *
     * <p>This method never invents an alias or expands the delegation scope: once the registry
     * resolves a registered name, that name is returned even when it is absent from
     * {@code allowedSubagentTypes}, so the caller rejects it instead of remapping it to a different
     * allowed sibling sharing the same canonical key.</p>
     *
     * @param parentAgent parent agent owning the subagent registry, may be {@code null}
     * @param requested requested type, may be {@code null}
     * @param allowedSubagentTypes names the caller may delegate to, {@code null} meaning "no limit"
     * @return resolved name, never {@code null}
     */
    public static String resolveSubagentTypeName(DeepAgent parentAgent, Object requested,
            Collection<String> allowedSubagentTypes) {
        String normalized = normalizeSubagentType(requested);
        String resolved = normalized;
        boolean registryResolved = false;

        Candidate candidate = findCandidate(candidatesOf(parentAgent), normalized);
        if (candidate != null && candidate.registeredName() != null && !candidate.registeredName().isEmpty()) {
            resolved = candidate.registeredName();
            registryResolved = true;
        }

        if (allowedSubagentTypes == null || allowedSubagentTypes.contains(resolved)) {
            return resolved;
        }
        if (registryResolved) {
            return resolved;
        }

        String key = canonicalSubagentKey(resolved);
        if (key.isEmpty()) {
            return resolved;
        }
        List<String> matches = new ArrayList<>();
        for (String name : allowedSubagentTypes) {
            if (name != null && key.equals(canonicalSubagentKey(name))) {
                matches.add(name);
            }
        }
        return matches.size() == 1 ? matches.get(0) : resolved;
    }

    /**
     * Collects the candidates a parent agent declares as its subagent specs.
     *
     * @param parentAgent parent agent, may be {@code null}
     * @return candidates in declaration order, empty when the parent declares none
     */
    public static List<Candidate> candidatesOf(DeepAgent parentAgent) {
        if (parentAgent == null) {
            return List.of();
        }
        Map<String, Object> subagents = parentAgent.getSubagents();
        if (subagents == null || subagents.isEmpty()) {
            return List.of();
        }
        List<Candidate> candidates = new ArrayList<>(subagents.size());
        for (Object spec : subagents.values()) {
            String name = registeredSubagentName(spec);
            if (!name.isEmpty()) {
                candidates.add(new Candidate(spec, name));
            }
        }
        return candidates;
    }

    private static String cardName(String name) {
        return name == null ? "" : name;
    }

    private static boolean isDashVariant(char value) {
        return value == '\u2010'
                || value == '\u2011'
                || value == '\u2012'
                || value == '\u2013'
                || value == '\u2014'
                || value == '\u2015'
                || value == '\u2212'
                || value == '\uff0d';
    }

    /**
     * A registered subagent declaration paired with its registered name.
     *
     * @param spec underlying spec object ({@link SubAgentConfig}, legacy spec or {@link DeepAgent})
     * @param registeredName name the spec is registered under, never {@code null}
     */
    public record Candidate(Object spec, String registeredName) {
    }
}
