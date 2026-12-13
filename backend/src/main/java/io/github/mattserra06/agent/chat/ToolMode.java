package io.github.mattserra06.agent.chat;

import java.util.Locale;

import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** How the model calls its tools during a run. */
public enum ToolMode {

    /** One call at a time, each one a round trip to the model. */
    CLASSIC,

    /**
     * The model writes a JavaScript program that calls the tools, run in a sandbox: only
     * what the program returns goes back to the model. See {@link CodeMode}.
     */
    CODE;

    /**
     * @param name {@code classic} or {@code code}, in any case; {@code null} or blank for classic
     * @throws ResponseStatusException 400 for any other name
     */
    public static ToolMode of(@Nullable String name) {
        if (name == null || name.isBlank()) {
            return CLASSIC;
        }
        try {
            return valueOf(name.strip().toUpperCase(Locale.ROOT));
        }
        catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Unknown mode " + name + ": classic or code");
        }
    }
}
