package com.example.wallet.config;

import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SQLErrorCodeSQLExceptionTranslator;

/**
 * Since Spring 6, JdbcTemplate's default translator ignores the bundled Postgres error codes
 * (it reads sql-error-codes.xml only if the APP ships one). So Postgres 55P03 "lock timeout"
 * from a JdbcTemplate call came out as UncategorizedSQLException and became a 500, while the
 * same error through JPA became CannotAcquireLockException (503). Found on the first real run
 * (TransferRaceTest.twinStuckWaitingOnTheKeyGets503NotInternalError).
 *
 * This translator maps by SQLSTATE using Spring's Postgres table: 55P03 → CannotAcquireLockException,
 * 40P01 → DeadlockLoserDataAccessException, 23505 → DuplicateKeyException. Boot's JdbcClient and
 * NamedParameterJdbcTemplate wrap this bean, so they get it too.
 */
@Configuration(proxyBeanMethods = false)
public class JdbcConfig {

    @Bean
    JdbcTemplate jdbcTemplate(DataSource dataSource) {
        JdbcTemplate template = new JdbcTemplate(dataSource);
        template.setExceptionTranslator(new SQLErrorCodeSQLExceptionTranslator(dataSource));
        return template;
    }
}
