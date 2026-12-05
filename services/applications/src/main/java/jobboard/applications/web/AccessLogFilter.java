package jobboard.applications.web;

import static net.logstash.logback.argument.StructuredArguments.kv;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * One JSON line per request: method, path, status, duration_ms at top level. request_id, trace_id and span_id come
 * from the MDC (the OpenTelemetry agent fills the last two). Headers, query and body are never logged.
 */
@Component
@Order(AccessLogFilter.ORDER)
public class AccessLogFilter extends OncePerRequestFilter {

    public static final String LOGGER_NAME = "jobboard.applications.access";
    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 10;
    private static final Logger ACCESS = LoggerFactory.getLogger(LOGGER_NAME);

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long start = System.nanoTime();
        int status = 500;
        try {
            chain.doFilter(request, response);
            status = response.getStatus();
        } finally {
            long durationMs = (System.nanoTime() - start) / 1_000_000L;
            ACCESS.info("request",
                    kv("method", request.getMethod()),
                    kv("path", request.getRequestURI()),
                    kv("status", status),
                    kv("duration_ms", durationMs));
        }
    }
}
