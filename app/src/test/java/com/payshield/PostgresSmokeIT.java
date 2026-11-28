package com.payshield;

import static org.assertj.core.api.Assertions.assertThat;

import com.payshield.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

class PostgresSmokeIT extends IntegrationTestBase {
    @Autowired JdbcClient jdbc;

    @Test
    void connectsToPostgres17() {
        String version = jdbc.sql("select version()").query(String.class).single();
        assertThat(version).startsWith("PostgreSQL 17");
    }
}
