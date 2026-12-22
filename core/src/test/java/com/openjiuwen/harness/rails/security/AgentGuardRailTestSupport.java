/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.harness.rails.security;

import com.openjiuwen.core.common.logging.LogManager;
import com.openjiuwen.core.common.logging.LoggerProtocol;
import com.openjiuwen.harness.rails.CallbackContext;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Shared helpers for the {@link AgentGuardRail} unit tests: context builders, an
 * in-memory session, and a capture of the {@code [agent-guard]} audit lines.
 *
 * <p>No shared mutable test state crosses test methods: audit lines are cleared in
 * every {@code @BeforeEach} and each test builds its own rail and session.</p>
 *
 * @since 0.1.19
 */
final class AgentGuardRailTestSupport {

    private static final LoggerProtocol CAPTURE = new AuditCapture();

    static {
        LogManager.registerLogger("common", CAPTURE);
    }

    private AgentGuardRailTestSupport() {
        throw new UnsupportedOperationException("utility class");
    }

    static CallbackContext ctx(Map<String, Object> values) {
        return new CallbackContext(null, new LinkedHashMap<>(values));
    }

    static Map<String, Object> userMessage(String text) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("user_message_parts", new ArrayList<>(List.of(text)));
        values.put("user_message_source", "query");
        return values;
    }

    static Map<String, Object> toolCall(String toolName, Map<String, Object> args) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("tool_name", toolName);
        values.put("tool_args", args);
        values.put("tool_result", null);
        return values;
    }

    static Map<String, Object> toolResult(String toolName, Map<String, Object> args, Object result) {
        Map<String, Object> values = toolCall(toolName, args);
        values.put("tool_result", result);
        return values;
    }

    static Map<String, Object> withSession(Map<String, Object> values, FakeSession session) {
        values.put("session", session);
        return values;
    }

    static void clearAudit() {
        AuditCapture.clear();
    }

    static String findAudit(String... fragments) {
        return AuditCapture.find(fragments);
    }

    static List<String> auditLines() {
        return AuditCapture.lines();
    }

    /**
     * In-memory session double; production sessions override more hooks, the guard
     * only touches these five.
     */
    static final class FakeSession implements com.openjiuwen.core.session.AgentSessionApi {
        private final String id;
        private final Map<String, Object> state = new LinkedHashMap<>();

        FakeSession(String id) {
            this.id = id;
        }

        @Override
        public String getSessionId() {
            return id;
        }

        @Override
        public Object getState(String key) {
            return state.get(key);
        }

        @Override
        public void updateState(Map<String, Object> data) {
            state.putAll(data);
        }

        @Override
        public void writeStream(Object data) {
        }

        @Override
        public Iterator<Object> streamIterator() {
            return Collections.<Object>emptyList().iterator();
        }
    }

    private static final class AuditCapture implements LoggerProtocol {
        private static final String PREFIX = "[agent-guard]";
        private static final List<String> LINES = new ArrayList<>();
        private final LoggerProtocol previous;

        AuditCapture() {
            this.previous = LogManager.getLogger("common");
        }

        static void clear() {
            synchronized (LINES) {
                LINES.clear();
            }
        }

        static List<String> lines() {
            synchronized (LINES) {
                return List.copyOf(LINES);
            }
        }

        static String find(String... fragments) {
            synchronized (LINES) {
                for (String line : LINES) {
                    boolean matched = true;
                    for (String fragment : fragments) {
                        if (!line.contains(fragment)) {
                            matched = false;
                            break;
                        }
                    }
                    if (matched) {
                        return line;
                    }
                }
            }
            return null;
        }

        private static void accept(String message) {
            if (message == null) {
                return;
            }
            int index = message.indexOf(PREFIX);
            if (index < 0) {
                return;
            }
            synchronized (LINES) {
                LINES.add(message.substring(index + PREFIX.length()).trim());
            }
        }

        /**
         * Renders SLF4J-style {@code {}} placeholders the same way the logging backend
         * would, so the capture sees the final audit text.
         */
        private static String format(String msg, Object... args) {
            if (msg == null || args == null || args.length == 0) {
                return msg;
            }
            StringBuilder out = new StringBuilder();
            int argIndex = 0;
            int from = 0;
            while (argIndex < args.length) {
                int at = msg.indexOf("{}", from);
                if (at < 0) {
                    break;
                }
                out.append(msg, from, at).append(args[argIndex++]);
                from = at + 2;
            }
            out.append(msg.substring(from));
            return out.toString();
        }

        @Override
        public void info(String msg, Object... args) {
            accept(format(msg, args));
            previous.info(msg, args);
        }

        @Override
        public void debug(String msg, Object... args) {
            previous.debug(msg, args);
        }

        @Override
        public void warning(String msg, Object... args) {
            accept(format(msg, args));
            previous.warning(msg, args);
        }

        @Override
        public void error(String msg, Object... args) {
            previous.error(msg, args);
        }

        @Override
        public void critical(String msg, Object... args) {
            previous.critical(msg, args);
        }

        @Override
        public void exception(String msg, Throwable throwable, Object... args) {
            previous.exception(msg, throwable, args);
        }

        @Override
        public void log(int level, String msg, Object... args) {
            previous.log(level, msg, args);
        }

        @Override
        public void setLevel(int level) {
            previous.setLevel(level);
        }

        @Override
        public Map<String, Object> getConfig() {
            return previous.getConfig();
        }

        @Override
        public void reconfigure(Map<String, Object> config) {
            previous.reconfigure(config);
        }
    }
}
