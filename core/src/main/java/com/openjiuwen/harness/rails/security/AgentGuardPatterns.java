/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.security;

import com.openjiuwen.core.common.logging.Loggers;
import com.openjiuwen.core.common.logging.LoggerProtocol;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Pattern compilation helper.
 *
 * <p>Every built-in and user-supplied expression is compiled once, at rail
 * construction, and reused afterwards. A single bad expression is skipped instead of
 * failing the whole rail, matching the fail-open principle of the guard.</p>
 *
 * <p>All expressions are compiled case-insensitive, matching the reference
 * implementation: patterns are written in lower case and matched against
 * lower-cased text.</p>
 *
 * @since 0.1.19
 */
final class AgentGuardPatterns {

    private static final LoggerProtocol LOGGER = Loggers.COMMON;

    private static final int FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.DOTALL;

    private AgentGuardPatterns() {
        throw new UnsupportedOperationException("utility class");
    }

    /**
     * Compiles one expression, skipping invalid syntax.
     *
     * @param expression regular expression, may be {@code null}
     * @return compiled pattern, or {@code null} when the expression is blank or invalid
     */
    static Pattern compile(String expression) {
        if (expression == null || expression.isBlank()) {
            return null;
        }
        try {
            return Pattern.compile(expression, FLAGS);
        } catch (PatternSyntaxException exception) {
            LOGGER.warning("[agent-guard] invalid pattern skipped: " + exception.getDescription());
            return null;
        }
    }

    /**
     * Compiles a list of expressions, dropping the invalid ones.
     *
     * @param expressions regular expressions
     * @return compiled patterns in input order
     */
    static List<Pattern> compileAll(List<String> expressions) {
        List<Pattern> compiled = new ArrayList<>();
        if (expressions == null) {
            return compiled;
        }
        for (String expression : expressions) {
            Pattern pattern = compile(expression);
            if (pattern != null) {
                compiled.add(pattern);
            }
        }
        return compiled;
    }

    /**
     * Compiles the compact form of an expression.
     *
     * <p>Compact patterns are the equivalents of the regular expressions with every
     * whitespace removed; the engine derives them so a flag only declares its
     * readable form.</p>
     *
     * @param expression regular expression written with whitespace
     * @return compiled compact pattern, or {@code null} when the expression is blank or invalid
     */
    static Pattern compileCompact(String expression) {
        if (expression == null || expression.isBlank()) {
            return null;
        }
        return compile(expression.replaceAll("\\s+", ""));
    }

    /**
     * Returns whether at least one pattern matches the text.
     *
     * @param patterns compiled patterns
     * @param text     text to search
     * @return {@code true} when any pattern matches
     */
    static boolean anyMatch(List<Pattern> patterns, String text) {
        if (patterns == null || patterns.isEmpty() || text == null || text.isEmpty()) {
            return false;
        }
        for (Pattern pattern : patterns) {
            if (pattern.matcher(text).find()) {
                return true;
            }
        }
        return false;
    }
}
