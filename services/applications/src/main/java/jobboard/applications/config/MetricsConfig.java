package jobboard.applications.config;

import io.micrometer.core.instrument.config.MeterFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Scrape noise: /health and /metrics do not appear in the HTTP server metrics. */
@Configuration(proxyBeanMethods = false)
public class MetricsConfig {

    @Bean
    public MeterFilter denyScrapeAndHealthUris() {
        return MeterFilter.deny(id -> {
            String uri = id.getTag("uri");
            return "/health".equals(uri) || "/metrics".equals(uri);
        });
    }
}
