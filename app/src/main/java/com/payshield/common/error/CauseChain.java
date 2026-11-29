package com.payshield.common.error;

import java.util.StringJoiner;

/** Loggable exception summary: class names only, never messages (they can quote bodies, URLs or row values). */
public final class CauseChain {
    private static final int MAX_DEPTH = 8;
    private CauseChain() {}

    /** e.g. {@code ResourceAccessException>ConnectException}; at most 8 links, cycle-safe. */
    public static String of(Throwable e) {
        var chain = new StringJoiner(">");
        int depth = 0;
        for (Throwable t = e; t != null && depth++ < MAX_DEPTH; t = t.getCause() == t ? null : t.getCause()) chain.add(t.getClass().getSimpleName());
        return chain.toString();
    }
}
