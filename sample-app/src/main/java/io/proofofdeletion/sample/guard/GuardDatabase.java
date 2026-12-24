package io.proofofdeletion.sample.guard;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariDataSource;
import io.proofofdeletion.sample.PodProperties;
import jakarta.annotation.PreDestroy;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The separate database for deletion state and user keys. It is deliberately not a {@code DataSource} bean, so that
 * nothing reaches it, or backs it up, along with the app's database by accident.
 */
@Component
public class GuardDatabase {

    private final HikariDataSource pool;
    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;

    GuardDatabase(PodProperties properties) {
        var settings = properties.guard();
        pool = new HikariDataSource();
        pool.setPoolName("guard");
        pool.setJdbcUrl(settings.url());
        pool.setUsername(settings.username());
        pool.setPassword(settings.password());
        pool.setMaximumPoolSize(10);
        pool.setConnectionTimeout(5000);
        Flyway.configure().dataSource(pool).locations("classpath:db/guard").load().migrate();
        jdbc = JdbcClient.create(pool);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(pool));
    }

    DataSource dataSource() {
        return pool;
    }

    public JdbcClient jdbc() {
        return jdbc;
    }

    public TransactionTemplate transaction() {
        return transaction;
    }

    @PreDestroy
    void close() {
        pool.close();
    }
}
