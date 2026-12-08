package com.java.yincools.domain;

import com.java.yincools.domain.model.EntryType;
import jakarta.persistence.EntityManagerFactory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * Schema fixes that ddl-auto=update can't do by itself. Runs once the
 * schema update has finished (it depends on the EntityManagerFactory) and
 * before the web server takes requests (it's a plain singleton, and the
 * server only starts after every singleton is ready). Every step is safe to
 * run on every boot.
 *
 * 1. ledger_entry.type: Hibernate pins the enum's values into the column
 *    when it first creates the table (a CHECK constraint on Postgres, an
 *    ENUM column on H2) and never widens it later, so adding an EntryType
 *    would make every insert of the new type fail on an existing database.
 *    The constraint is rebuilt from EntryType.values() whenever it's behind.
 *
 * 2. job.started_on: jobs that existed before "open jobs" were a thing were
 *    already under way, so they're marked started on their own date. This
 *    must happen exactly once (a job converted from a quote afterwards is
 *    supposed to have no start date), so it's recorded in app_migration.
 */
@Component
@Slf4j
public class SchemaUpgrade implements InitializingBean {

    static final String STARTED_ON_BACKFILL = "job-started-on-backfill";

    private final JdbcTemplate jdbc;

    public SchemaUpgrade(JdbcTemplate jdbc, EntityManagerFactory schemaReady) {
        this.jdbc = jdbc;
    }

    @Override
    public void afterPropertiesSet() {
        widenLedgerTypeColumn();
        jdbc.execute("create table if not exists app_migration (name varchar(100) primary key, ran_at timestamp)");
        runOnce(STARTED_ON_BACKFILL, () -> {
            int n = jdbc.update("update job set started_on = date where started_on is null");
            log.info("Migration: marked {} existing job(s) as started on their own date", n);
        });
    }

    void widenLedgerTypeColumn() {
        String product = databaseProduct();
        List<String> wanted = Arrays.stream(EntryType.values()).map(Enum::name).toList();
        if (product.contains("postgres")) {
            List<String[]> checks = jdbc.query("""
                    select c.conname, pg_get_constraintdef(c.oid)
                    from pg_constraint c join pg_class t on t.oid = c.conrelid
                    where t.relname = 'ledger_entry' and c.contype = 'c'
                    """, (rs, i) -> new String[] {rs.getString(1), rs.getString(2)});
            for (String[] check : checks) {
                String def = check[1];
                boolean aboutType = def.contains("(type)");
                if (aboutType && wanted.stream().anyMatch(v -> !def.contains("'" + v + "'"))) {
                    jdbc.execute("alter table ledger_entry drop constraint \"" + check[0] + "\"");
                    jdbc.execute("alter table ledger_entry add constraint \"" + check[0] + "\" check (type in ("
                            + quoted(wanted) + "))");
                    log.info("Migration: widened ledger_entry.type to allow {}", wanted);
                }
            }
        } else if (product.contains("h2")) {
            List<String> types = jdbc.queryForList("""
                    select data_type from information_schema.columns
                    where upper(table_name) = 'LEDGER_ENTRY' and upper(column_name) = 'TYPE'
                    """, String.class);
            if (!types.isEmpty() && "ENUM".equalsIgnoreCase(types.get(0))) {
                List<String> have = jdbc.queryForList("""
                        select value_name from information_schema.enum_values
                        where upper(object_name) = 'LEDGER_ENTRY' and upper(enum_identifier) = (
                            select dtd_identifier from information_schema.columns
                            where upper(table_name) = 'LEDGER_ENTRY' and upper(column_name) = 'TYPE')
                        """, String.class);
                if (!have.containsAll(wanted)) {
                    jdbc.execute("alter table ledger_entry alter column type enum(" + quoted(wanted) + ")");
                    log.info("Migration: widened ledger_entry.type to allow {}", wanted);
                }
            }
        }
    }

    private void runOnce(String name, Runnable step) {
        Integer done = jdbc.queryForObject("select count(*) from app_migration where name = ?", Integer.class, name);
        if (done != null && done > 0) {
            return;
        }
        step.run();
        jdbc.update("insert into app_migration (name, ran_at) values (?, current_timestamp)", name);
    }

    private String databaseProduct() {
        try (Connection c = jdbc.getDataSource().getConnection()) {
            return c.getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT);
        } catch (SQLException e) {
            throw new IllegalStateException("Couldn't read database type", e);
        }
    }

    private static String quoted(List<String> values) {
        return values.stream().map(v -> "'" + v + "'").collect(Collectors.joining(","));
    }
}
