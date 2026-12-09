package com.truesight.support;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Proves V6 can upgrade a Sprint 5 database that already holds data, as the live site's does: a ticker a CSV upload let
 * into a portfolio twice is kept once (its earliest row), a portfolio then refuses a second row of one ticker, and a
 * report may be a 40-F.
 */
@IntegrationTest
class Migration6IT {

    @Autowired
    DataSource dataSource;

    @Test
    void migrationSixKeepsTheEarliestRowOfATwiceHeldTickerAndAcceptsFortyF() throws Exception {
        String schema = "migration6_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        try {
            flyway(schema, MigrationVersion.fromVersion("5")).migrate();
            long portfolioId;
            long firstId;
            long otherPortfolioId;
            try (Connection connection = dataSource.getConnection()) {
                String originalSchema = connection.getSchema();
                try {
                    connection.setSchema(schema);
                    long userId = insertedId(connection,
                            "INSERT INTO users (email) VALUES ('existing@example.com') RETURNING id");
                    portfolioId = insertedId(connection, "INSERT INTO portfolios (user_id, name) VALUES ("
                            + userId + ", 'Existing') RETURNING id");
                    otherPortfolioId = insertedId(connection, "INSERT INTO portfolios (user_id, name) VALUES ("
                            + userId + ", 'Other') RETURNING id");
                    firstId = insertedId(connection, "INSERT INTO holdings (portfolio_id, ticker, weight) VALUES ("
                            + portfolioId + ", 'AAA', 10) RETURNING id");
                    insertedId(connection, "INSERT INTO holdings (portfolio_id, ticker, weight) VALUES ("
                            + portfolioId + ", 'AAA', 20) RETURNING id");
                    insertedId(connection, "INSERT INTO holdings (portfolio_id, ticker, weight) VALUES ("
                            + otherPortfolioId + ", 'AAA', 30) RETURNING id");
                } finally {
                    connection.setSchema(originalSchema);
                }
            }

            flyway(schema, null).migrate();

            try (Connection connection = dataSource.getConnection()) {
                String originalSchema = connection.getSchema();
                try {
                    connection.setSchema(schema);
                    try (Statement statement = connection.createStatement();
                         ResultSet kept = statement.executeQuery("SELECT id FROM holdings WHERE portfolio_id = "
                                 + portfolioId)) {
                        assertThat(kept.next()).isTrue();
                        assertThat(kept.getLong("id")).isEqualTo(firstId);
                        assertThat(kept.next()).isFalse();
                    }
                    // Another portfolio's row of the same ticker is its own holding, and stays.
                    try (Statement statement = connection.createStatement();
                         ResultSet other = statement.executeQuery("SELECT count(*) FROM holdings WHERE portfolio_id = "
                                 + otherPortfolioId)) {
                        other.next();
                        assertThat(other.getLong(1)).isEqualTo(1);
                    }
                    assertThatThrownBy(() -> insertedId(connection, "INSERT INTO holdings (portfolio_id, ticker) "
                            + "VALUES (" + portfolioId + ", 'AAA') RETURNING id")).isInstanceOf(SQLException.class);

                    long companyId = insertedId(connection,
                            "INSERT INTO companies (name) VALUES ('Canadian Company') RETURNING id");
                    assertThat(insertedId(connection, "INSERT INTO reports (company_id, form, accession_number, "
                            + "filing_date, url, text) VALUES (" + companyId + ", '40-F', 'forty-f', '2026-03-27', "
                            + "'https://example.com', 'text') RETURNING id")).isPositive();
                    assertThatThrownBy(() -> insertedId(connection, "INSERT INTO reports (company_id, form, "
                            + "accession_number, filing_date, url, text) VALUES (" + companyId + ", '10-Q', "
                            + "'quarterly', '2026-03-27', 'https://example.com', 'text') RETURNING id"))
                            .isInstanceOf(SQLException.class);
                } finally {
                    connection.setSchema(originalSchema);
                }
            }
        } finally {
            try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA IF EXISTS \"" + schema + "\" CASCADE");
            }
        }
    }

    private Flyway flyway(String schema, MigrationVersion target) {
        var configuration = Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .schemas(schema)
                .defaultSchema(schema);
        if (target != null) {
            configuration.target(target);
        }
        return configuration.load();
    }

    private long insertedId(Connection connection, String sql) throws Exception {
        try (Statement statement = connection.createStatement(); ResultSet result = statement.executeQuery(sql)) {
            result.next();
            return result.getLong(1);
        }
    }
}
