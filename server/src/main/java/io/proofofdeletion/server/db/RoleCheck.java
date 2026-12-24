package io.proofofdeletion.server.db;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Row-level security does not apply to a superuser, so a server connected as one would isolate nothing. */
@Component
class RoleCheck implements ApplicationRunner {

    private final JdbcClient jdbc;

    RoleCheck(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments arguments) {
        boolean bypasses = jdbc.sql("""
                        SELECT r.rolsuper OR r.rolbypassrls
                            OR EXISTS (SELECT 1 FROM pg_class c WHERE c.relname = 'run' AND c.relowner = r.oid)
                          FROM pg_roles r WHERE r.rolname = current_user
                        """)
                .query(Boolean.class).single();
        if (bypasses) {
            throw new IllegalStateException("Refusing to run: the database role bypasses row-level security. "
                    + "Connect as pod_server_app.");
        }
    }
}
