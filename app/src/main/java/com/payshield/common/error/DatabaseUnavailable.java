package com.payshield.common.error;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.CannotCreateTransactionException;

/** Recognises "the database could not be reached" anywhere in a cause chain (as opposed to a bug or a constraint violation). */
public final class DatabaseUnavailable {
    private static final int MAX_DEPTH = 8;
    private DatabaseUnavailable() {}

    public static boolean causedBy(Throwable e) {
        int depth = 0;
        for (Throwable t = e; t != null && depth++ < MAX_DEPTH; t = t.getCause() == t ? null : t.getCause())
            if (t instanceof DataAccessResourceFailureException || t instanceof CannotCreateTransactionException
                || t instanceof SQLTransientConnectionException
                // SQL standard class 08 = connection exception (pgjdbc 08006: I/O error on a connection that died while idle)
                || (t instanceof SQLException s && s.getSQLState() != null && s.getSQLState().startsWith("08"))
                // HikariCP 7's proxy for a connection it already evicted as broken (no SQLState); typically surfaces as the
                // rollback failure that masks the original I/O error ("Application exception overridden by rollback exception")
                || (t instanceof SQLException s && s.getSQLState() == null && "Connection is closed".equals(s.getMessage()))
                || t.getClass().getName().equals("org.hibernate.exception.JDBCConnectionException")) return true;
        return false;
    }
}
