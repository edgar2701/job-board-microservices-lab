package jobboard.applications.web;

import org.springframework.stereotype.Component;
import org.springframework.jdbc.core.simple.JdbcClient;

@Component
public class JdbcDbPing implements DbPing {

    private final JdbcClient jdbc;

    public JdbcDbPing(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void ping() {
        jdbc.sql("select 1").query(Integer.class).single();
    }
}
