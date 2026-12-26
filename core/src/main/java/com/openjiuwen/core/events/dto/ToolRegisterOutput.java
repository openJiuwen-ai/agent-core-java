package com.openjiuwen.core.events.dto;

/**
 * Output payload for {@code tool.register}.
 *
 * @param accepted whether the registration was accepted
 * @param toolName the name that was registered, {@code null} when rejected
 */
public record ToolRegisterOutput(boolean accepted, String toolName) {

    /**
     * Convenience factory for an accepted registration.
     *
     * @param toolName the registered name
     * @return an accepted output
     */
    public static ToolRegisterOutput accepted(String toolName) {
        return new ToolRegisterOutput(true, toolName);
    }

    /**
     * Convenience factory for a rejected registration.
     *
     * @return a rejected output
     */
    public static ToolRegisterOutput rejected() {
        return new ToolRegisterOutput(false, null);
    }
}
