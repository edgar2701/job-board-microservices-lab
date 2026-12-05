package jobboard.applications.config;

/** JDBC connection parts. The password is masked in toString, so logs and exception messages never carry it. */
public record JdbcCreds(String jdbcUrl, String user, String password) {

    @Override
    public String toString() {
        return "JdbcCreds[jdbcUrl=" + jdbcUrl + ", user=" + user + ", password=***]";
    }
}
