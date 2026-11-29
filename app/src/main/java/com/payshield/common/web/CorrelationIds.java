package com.payshield.common.web;

import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;

/**
 * The correlation id lives in the MDC under {@value #MDC_KEY}: every log line prints it ({@code [cid=...]}) and AuditLog
 * stores it. Ids are generated or validated against {@link #VALID} (mirrors ck_audit_correlation), so client input can
 * never inject text into logs.
 */
public final class CorrelationIds {
    public static final String HEADER = "X-Correlation-Id", MDC_KEY = "correlationId";
    static final Pattern VALID = Pattern.compile("[A-Za-z0-9-]{8,64}");
    private CorrelationIds() {}

    public static boolean valid(String id) { return id != null && VALID.matcher(id).matches(); }

    /** Background work (a job's unit of work) gets its own id, e.g. {@code recon-<uuid>}; restores the previous one on close. */
    public static Scope open(String prefix) { return put(prefix + "-" + UUID.randomUUID()); }

    static Scope put(String id) {
        String previous = MDC.get(MDC_KEY);
        MDC.put(MDC_KEY, id);
        return () -> { if (previous == null) MDC.remove(MDC_KEY); else MDC.put(MDC_KEY, previous); };
    }

    public interface Scope extends AutoCloseable { @Override void close(); }
}
