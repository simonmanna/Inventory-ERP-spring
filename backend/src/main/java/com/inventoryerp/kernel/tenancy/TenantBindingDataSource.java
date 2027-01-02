package com.inventoryerp.kernel.tenancy;

import com.inventoryerp.kernel.common.BusinessZone;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * IPR S-6 (ADR-S093): binds every pooled connection to the caller's tenant when it is taken from the pool, so the
 * row-level security policy (V214) is a backstop for every statement run for a tenant — also the many reads that run
 * outside a transaction ({@link TenantAwareTransactionManager} only covers transactions).
 *
 * <p>On each checkout it runs {@code set_config('app.org_id', <tenant or ''>, false)}: the tenant's id when
 * {@link TenantContext} has one, otherwise the empty string (the documented system mode of jobs, login, bootstrap,
 * {@link InstallWide} and {@link TenantContext#unscoped}). Setting it on every checkout, never only on tenant ones, means
 * a value can never leak from one borrower of a connection to the next. A transaction still applies its own
 * {@code SET LOCAL} on top, as before.
 */
public class TenantBindingDataSource extends DelegatingDataSource implements AutoCloseable {

    static final String BIND_SQL = bindSql(false);

    public TenantBindingDataSource(DataSource target) {
        super(target);
    }

    @Override
    public Connection getConnection() throws SQLException {
        return bind(obtainTargetDataSource().getConnection());
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        return bind(obtainTargetDataSource().getConnection(username, password));
    }

    /**
     * Sets {@code app.org_id} and, from it, {@code app.time_zone}: the company's zone, which SQL cuts days with
     * ({@code company_day}, V864). {@code app.user_id} is the person, or empty when nobody is known; the price history
     * reads it (V887.14). Parameters: the tenant, the person, the tenant again, then the server default for work without a
     * tenant. {@code company_here} (V887.18) refuses a company that has moved to its own server ({@link CompanyMoved}).
     * Two statements in one round trip; the second one reads the company's row under the tenant the first one set.
     */
    static String bindSql(boolean forTransaction) {
        return "SELECT set_config('app.org_id', company_here(?), " + forTransaction + "), set_config('app.user_id', ?, "
                + forTransaction + "); SELECT set_config('app.time_zone',"
                + " postgres_zone(COALESCE((SELECT timezone FROM \"Organization\" WHERE id = ?), ?)), " + forTransaction
                + ")";
    }

    static void bind(PreparedStatement ps, String org) throws SQLException {
        ps.setString(1, org);
        String person = TenantContext.userId();
        ps.setString(2, person == null ? "" : person);
        ps.setString(3, org);
        ps.setString(4, BusinessZone.server().getId());
        ps.execute();
    }

    /** Set the tenant (or none) and its time zone on this connection's session. */
    static Connection bind(Connection connection) throws SQLException {
        String org = TenantContext.optionalOrganizationId();
        try (PreparedStatement ps = connection.prepareStatement(BIND_SQL)) {
            bind(ps, org == null ? "" : org);
            if (!connection.getAutoCommit()) {
                // A pool handing out connections with auto-commit off: commit so a later rollback cannot undo the
                // binding (a GUC set in a rolled-back transaction reverts to the previous borrower's value).
                connection.commit();
            }
        } catch (SQLException | RuntimeException e) {
            connection.close();
            throw e;
        }
        return connection;
    }

    /** Closes the pool on context shutdown (Spring calls {@code close()} on the exposed bean, which is this wrapper). */
    @Override
    public void close() throws Exception {
        if (obtainTargetDataSource() instanceof AutoCloseable pool) {
            pool.close();
        }
    }

    /**
     * IPR review 1 (finding 6): unwrapping to {@link DataSource} (or to this class) answers this wrapper, never the raw
     * pool, whose connections would keep the previous borrower's {@code app.org_id}. Only pool-specific types (the
     * Hikari pool and its MXBeans, for metrics) reach the pool. Spring Boot still finds the pool for the derived Flyway
     * data source through {@link #getTargetDataSource()} (this class is a {@code DelegatingDataSource}).
     */
    @Override
    @SuppressWarnings("unchecked")
    public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) {
            return (T) this;
        }
        DataSource target = obtainTargetDataSource();
        if (iface.isInstance(target)) {
            return (T) target;
        }
        return target.unwrap(iface);
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) throws SQLException {
        if (iface.isInstance(this)) {
            return true;
        }
        DataSource target = obtainTargetDataSource();
        return iface.isInstance(target) || target.isWrapperFor(iface);
    }
}
