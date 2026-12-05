package jobboard.applications;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.PropertiesPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import org.springframework.mock.env.MockEnvironment;

/**
 * server.address comes from application.properties: BIND_ADDRESS when set, 127.0.0.1 otherwise. The environment is
 * built from the real file with no system environment mixed in, so a BIND_ADDRESS exported in the shell cannot
 * change the default case, and no container is started.
 */
class BindAddressTest {

    private static String serverAddress(String bindAddress) throws Exception {
        MockEnvironment env = new MockEnvironment();
        Properties file = PropertiesLoaderUtils.loadProperties(new ClassPathResource("application.properties"));
        env.getPropertySources().addLast(new PropertiesPropertySource("application.properties", file));
        if (bindAddress != null) {
            env.setProperty("BIND_ADDRESS", bindAddress);
        }
        return env.getProperty("server.address");
    }

    @Test
    void defaultsToLoopbackWhenBindAddressIsUnset() throws Exception {
        assertThat(serverAddress(null)).isEqualTo("127.0.0.1");
    }

    @Test
    void usesBindAddressWhenSet() throws Exception {
        assertThat(serverAddress("0.0.0.0")).isEqualTo("0.0.0.0");
    }
}
