package com.payshield.support;

import com.payshield.common.error.PayShieldException;
import com.payshield.common.money.Money;
import com.payshield.common.money.MoneyFormatter;
import com.payshield.payment.state.CustomerView;
import com.payshield.payment.state.ProviderStatus;
import com.payshield.payment.state.RecoveryStatus;
import com.payshield.payment.state.WalletStatus;
import com.payshield.reconciliation.ReconciliationProperties;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Screen 4's read side. Admins see every fact and every raw audit code (customers see the curated {@link CustomerTimeline}).
 * Rows carry ids and codes only: no email, no payload, no payload hash. SQL is built from constant fragments; every value
 * is a bound parameter and every filter is an enum or an allow-listed search token.
 */
@Service
public class AdminCases {
    public enum StatusFilter {
        ACTIVE("Open + escalated"), OPEN("Open"), ESCALATED("Escalated"), RESOLVED("Resolved"), ALL("All");
        public final String label;
        StatusFilter(String label) { this.label = label; }
        public String getLabel() { return label; }
    }
    public enum Reason {
        CONFIRMATION_OVERDUE("Confirmation overdue"), INITIATION_UNKNOWN("Initiation unknown"),
        CREDIT_PENDING("Credit pending"), REFUND_PENDING("Refund pending"), PROVIDER_DATA_CONFLICT("Provider data conflict");
        public final String label;
        Reason(String label) { this.label = label; }
        public String getLabel() { return label; }
        static String labelOf(String code) {
            try { return valueOf(code).label; } catch (IllegalArgumentException e) { return code; }
        }
    }
    /** Support reference (8 chars), provider reference, full case or intent id: exact match, never a pattern. */
    public static final Pattern SEARCH = Pattern.compile("[A-Za-z0-9-]{1,64}");
    public static final int PAGE_SIZE = 25;
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    public record Filter(StatusFilter status, Reason reason, String q, int page) {
        public Filter {
            if (status == null) status = StatusFilter.ACTIVE;
            if (q != null && q.isBlank()) q = null;
            if (q != null && !SEARCH.matcher(q).matches()) throw new IllegalArgumentException("invalid search");
            if (page < 0 || page > 10_000) throw new IllegalArgumentException("invalid page");
        }
    }
    public record Row(UUID caseId, String supportRef, String providerReference, long amountPaise, String amountFormatted,
                      String status, String reason, String reasonLabel, int retryCount, String providerStatus, String walletStatus,
                      String recoveryStatus, String ageLabel, int slaPercent, int slaStep, String slaLabel, String slaTone,
                      String nextAction, String lastError) {}
    public record Counts(long open, long escalated, long resolvedToday, String oldestOpen) {}
    public record Page(List<Row> items, int page, int pageSize, long total, boolean hasNext, Counts counts) {}

    public record Facts(UUID caseId, String status, String reason, String reasonLabel, int retryCount, Instant openedAt, Instant nextCheckAt,
                        Instant resolvedAt, String lastError, String recheckRequestedBy, String ageLabel, String slaLabel,
                        UUID intentId, String supportRef, UUID customerId, UUID attemptId, String providerReference, long amountPaise,
                        String amountFormatted, String currency, String providerStatus, String walletStatus, String recoveryStatus,
                        String customerView, Instant attemptCreatedAt, Instant providerVerifiedAt) {}
    public record ProviderEvent(String eventId, String type, Instant occurredAt, Instant receivedAt, String status, String note, int deliveries) {}
    public record LedgerEntry(String type, long amountPaise, String amountFormatted, long balanceAfterPaise, Instant createdAt) {}
    public record AuditItem(Instant at, String entity, String actor, String action, String correlationId, JsonNode details) {}
    public record Detail(Facts facts, List<ProviderEvent> providerEvents, List<LedgerEntry> walletEntries, List<AuditItem> timeline) {}

    private static final String FROM = """
         from reconciliation_cases c
         join payment_attempts a on a.id = c.attempt_id
         join topup_intents i on i.id = a.intent_id
        """;

    private final JdbcClient jdbc; private final ReconciliationProperties props; private final MoneyFormatter fmt; private final JsonMapper json;
    AdminCases(JdbcClient jdbc, ReconciliationProperties props, MoneyFormatter fmt, JsonMapper json) {
        this.jdbc = jdbc; this.props = props; this.fmt = fmt; this.json = json;
    }

    public Page list(Filter f, Instant now) {
        var where = new StringBuilder(" where true");
        var params = new HashMap<String, Object>();
        switch (f.status()) {
            case ACTIVE -> where.append(" and c.status <> 'RESOLVED'");
            case ALL -> { }
            default -> { where.append(" and c.status = :status"); params.put("status", f.status().name()); }
        }
        if (f.reason() != null) { where.append(" and c.reason = :reason"); params.put("reason", f.reason().name()); }
        if (f.q() != null) {
            where.append(" and (upper(left(i.id::text, 8)) = :qu or upper(a.provider_reference) = :qu or c.id::text = :ql or i.id::text = :ql)");
            params.put("qu", f.q().toUpperCase(Locale.ROOT)); params.put("ql", f.q().toLowerCase(Locale.ROOT));
        }
        long total = jdbc.sql("select count(*)" + FROM + where).params(params).query(Long.class).single();
        params.put("limit", PAGE_SIZE + 1); params.put("offset", f.page() * PAGE_SIZE);
        var rows = jdbc.sql("""
                select c.id, c.status, c.reason, c.retry_count, c.next_check_at, c.created_at, c.resolved_at, c.last_error,
                       c.recheck_requested_by, i.id, a.provider_reference, a.amount_paise, a.provider_status, a.wallet_status, a.recovery_status
                """ + FROM + where + " " + """
                 order by case c.status when 'ESCALATED' then 0 when 'OPEN' then 1 else 2 end, c.created_at, c.id
                 limit :limit offset :offset""")
            .params(params).query((rs, n) -> row(rs, now)).list();
        boolean hasNext = rows.size() > PAGE_SIZE;
        return new Page(hasNext ? rows.subList(0, PAGE_SIZE) : rows, f.page(), PAGE_SIZE, total, hasNext, counts(now));
    }

    private Row row(ResultSet rs, Instant now) throws SQLException {
        String status = rs.getString(2);
        Instant opened = instant(rs, 6), resolved = instant(rs, 7), next = instant(rs, 5);
        var age = Duration.between(opened, resolved != null ? resolved : now);
        int pct = (int) Math.min(100, Math.max(0, age.toMillis() * 100 / Math.max(1, props.escalateAfter().toMillis())));
        boolean done = "RESOLVED".equals(status), escalated = "ESCALATED".equals(status);
        String nextAction = done ? "Resolved " + fmt.stamp(resolved)
            : rs.getString(9) != null ? "Recheck queued"
            : escalated ? "Needs review"                    // a person acts next; no provider check is scheduled for it
            : "Auto-check at " + clock(next);
        long paise = rs.getLong(12);
        return new Row(rs.getObject(1, UUID.class), supportRef(rs.getObject(10, UUID.class)), rs.getString(11), paise, Money.formatInr(paise),
                       status, rs.getString(3), Reason.labelOf(rs.getString(3)), rs.getInt(4), rs.getString(13), rs.getString(14), rs.getString(15),
                       ageLabel(age), pct, Math.round(pct / 10f) * 10,
                       done ? "Closed" : escalated ? "Escalated" : sla(age),         // an escalated case is past its SLA decision
                       done ? "neutral" : escalated ? "warning" : pct >= 100 ? "danger" : pct >= 66 ? "warning" : "success",
                       nextAction, rs.getString(8));
    }

    private Counts counts(Instant now) {
        var dayStart = LocalDate.ofInstant(now, IST).atStartOfDay(IST).toInstant();
        return jdbc.sql("""
                select count(*) filter (where status = 'OPEN'), count(*) filter (where status = 'ESCALATED'),
                       count(*) filter (where status = 'RESOLVED' and resolved_at >= :day), min(created_at) filter (where status <> 'RESOLVED')
                  from reconciliation_cases""")
            .param("day", Timestamp.from(dayStart))
            .query((rs, n) -> {
                Instant oldest = instant(rs, 4);
                return new Counts(rs.getLong(1), rs.getLong(2), rs.getLong(3), oldest == null ? "—" : ageLabel(Duration.between(oldest, now)));
            }).single();
    }

    /** @throws PayShieldException NOT_FOUND for an unknown case */
    public Detail detail(UUID caseId, Instant now) {
        var facts = jdbc.sql("""
                select c.id, c.status, c.reason, c.retry_count, c.created_at, c.next_check_at, c.resolved_at, c.last_error, c.recheck_requested_by,
                       i.id, i.customer_id, a.id, a.provider_reference, a.amount_paise, a.currency, a.provider_status, a.wallet_status,
                       a.recovery_status, a.created_at, a.provider_verified_at
                """ + FROM + " where c.id = :id")
            .param("id", caseId)
            .query((rs, n) -> {
                Instant opened = instant(rs, 5), resolved = instant(rs, 7);
                var age = Duration.between(opened, resolved != null ? resolved : now);
                var view = CustomerView.derive(ProviderStatus.valueOf(rs.getString(16)), WalletStatus.valueOf(rs.getString(17)),
                                               RecoveryStatus.valueOf(rs.getString(18)));
                UUID intentId = rs.getObject(10, UUID.class);
                long paise = rs.getLong(14);
                return new Facts(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), Reason.labelOf(rs.getString(3)), rs.getInt(4),
                                 opened, instant(rs, 6), resolved, rs.getString(8), rs.getString(9), ageLabel(age),
                                 resolved != null ? "Closed" : "ESCALATED".equals(rs.getString(2)) ? "Escalated" : sla(age), intentId, supportRef(intentId), rs.getObject(11, UUID.class),
                                 rs.getObject(12, UUID.class), rs.getString(13), paise, Money.formatInr(paise), rs.getString(15),
                                 rs.getString(16), rs.getString(17), rs.getString(18), view.label, instant(rs, 19), instant(rs, 20));
            }).optional().orElseThrow(PayShieldException::notFound);

        var events = jdbc.sql("""
                select event_id, event_type, occurred_at, received_at, processing_status, processing_note, delivery_count
                  from provider_events where attempt_id = ? order by received_at, id""")
            .param(facts.attemptId())
            .query((rs, n) -> new ProviderEvent(rs.getString(1), rs.getString(2), instant(rs, 3), instant(rs, 4), rs.getString(5),
                                                rs.getString(6), rs.getInt(7))).list();
        var ledger = jdbc.sql("select entry_type, amount_paise, balance_after_paise, created_at from wallet_entries where attempt_id = ? order by created_at, id")
            .param(facts.attemptId())
            .query((rs, n) -> new LedgerEntry(rs.getString(1), rs.getLong(2), Money.formatInr(rs.getLong(2)), rs.getLong(3), instant(rs, 4))).list();
        var timeline = jdbc.sql("""
                select occurred_at, entity_type, actor, action, correlation_id, details_json::text from audit_events
                 where (entity_type = 'topup_intent' and entity_id = :intent)
                    or (entity_type = 'payment_attempt' and entity_id = :attempt)
                    or (entity_type = 'reconciliation_case' and entity_id in (select id from reconciliation_cases where attempt_id = :attempt))
                 order by id""")
            .param("intent", facts.intentId()).param("attempt", facts.attemptId())
            .query((rs, n) -> new AuditItem(instant(rs, 1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                                            json.readTree(rs.getString(6)))).list();
        return new Detail(facts, events, ledger, timeline);
    }

    static String supportRef(UUID intentId) { return intentId.toString().substring(0, 8).toUpperCase(Locale.ROOT); }

    private String sla(Duration age) {
        var left = props.escalateAfter().minus(age);
        return left.isNegative() || left.isZero() ? "SLA breached" : ageLabel(left) + " left";
    }

    private String clock(Instant at) { return at == null ? "—" : String.format("%tT IST", at.atZone(IST)); }

    static String ageLabel(Duration d) {
        long m = Math.max(0, d.toMinutes());
        if (m < 60) return m + " min";
        if (m < 24 * 60) return (m / 60) + " h " + (m % 60) + " min";
        return (m / (24 * 60)) + " d " + (m % (24 * 60)) / 60 + " h";
    }

    private static Instant instant(ResultSet rs, int col) throws SQLException {
        var odt = rs.getObject(col, OffsetDateTime.class);
        return odt == null ? null : odt.toInstant();
    }
}
