package jobboard.applications.config;

import java.net.URI;

/** Converts {@code postgresql://user:password@host:port/db} into JDBC parts. */
public final class DatabaseUrl {

    /** The only text reported for an invalid DATABASE_URL. The input carries the password and is never echoed. */
    public static final String INVALID_MESSAGE = "DATABASE_URL is invalid (not echoed)";

    private static final int DEFAULT_PORT = 5432;

    private DatabaseUrl() {
    }

    /**
     * Every failure throws the same message without a cause: URI parsing errors echo the whole input.
     * User and password are percent-decoded; a raw '#' or space in the password is a failure (encode it).
     */
    public static JdbcCreds toJdbc(String databaseUrl) {
        if (databaseUrl == null || databaseUrl.isBlank()) {
            throw invalid();
        }
        URI uri;
        try {
            uri = new URI(databaseUrl);
        } catch (java.net.URISyntaxException e) {
            throw invalid();
        }
        String scheme = uri.getScheme();
        if (!"postgresql".equals(scheme) && !"postgres".equals(scheme)) {
            throw invalid();
        }
        String host = uri.getHost();
        String userInfo = uri.getUserInfo();
        if (host == null || userInfo == null || !userInfo.contains(":")) {
            throw invalid();
        }
        String user = userInfo.substring(0, userInfo.indexOf(':'));
        String password = userInfo.substring(userInfo.indexOf(':') + 1);
        if (user.isEmpty() || password.isEmpty()) {
            throw invalid();
        }
        String path = uri.getRawPath();
        if (path == null || path.length() < 2) {
            throw invalid();
        }
        int port = uri.getPort() == -1 ? DEFAULT_PORT : uri.getPort();
        String query = uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery();
        return new JdbcCreds("jdbc:postgresql://" + host + ":" + port + path + query, user, password);
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException(INVALID_MESSAGE);
    }
}
