package jobboard.applications;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jobboard.applications.config.DatabaseUrl;
import jobboard.applications.config.JdbcCreds;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DatabaseUrlTest {

    @Test
    void convertsPlainUrl() {
        JdbcCreds creds = DatabaseUrl.toJdbc("postgresql://applications_svc:secret@127.0.0.1:5432/applications");
        assertThat(creds.jdbcUrl()).isEqualTo("jdbc:postgresql://127.0.0.1:5432/applications");
        assertThat(creds.user()).isEqualTo("applications_svc");
        assertThat(creds.password()).isEqualTo("secret");
    }

    @Test
    void defaultsPortAndAcceptsPostgresScheme() {
        JdbcCreds creds = DatabaseUrl.toJdbc("postgres://u:p@db.local/applications");
        assertThat(creds.jdbcUrl()).isEqualTo("jdbc:postgresql://db.local:5432/applications");
    }

    @Test
    void percentDecodesUserAndPassword() {
        JdbcCreds creds = DatabaseUrl.toJdbc("postgresql://us%40er:p%40ss%3Aword@127.0.0.1:5432/applications");
        assertThat(creds.user()).isEqualTo("us@er");
        assertThat(creds.password()).isEqualTo("p@ss:word");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "postgresql://u@127.0.0.1:5432/applications",
            "postgresql://:pw@127.0.0.1:5432/applications",
            "postgresql://u:@127.0.0.1:5432/applications",
            "mysql://u:pw@127.0.0.1:5432/applications",
            "postgresql://u:pa ss@127.0.0.1:5432/applications",
            "postgresql://u:pa#ss@127.0.0.1:5432/applications",
            "postgresql://u:pw@127.0.0.1:5432/",
            "not a url pw-leak",
    })
    void invalidInputGivesFixedMessageWithoutEcho(String input) {
        assertThatThrownBy(() -> DatabaseUrl.toJdbc(input))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(DatabaseUrl.INVALID_MESSAGE)
                .hasNoCause()
                .satisfies(e -> {
                    if (!input.isEmpty()) {
                        assertThat(e.getMessage()).doesNotContain("pw-leak", "pa ss", "pa#ss");
                    }
                });
    }

    @Test
    void toStringMasksThePassword() {
        JdbcCreds creds = DatabaseUrl.toJdbc("postgresql://applications_svc:topsecretvalue@127.0.0.1:5432/applications");
        assertThat(creds.toString()).doesNotContain("topsecretvalue").contains("password=***");
    }
}
