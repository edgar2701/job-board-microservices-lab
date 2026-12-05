package jobboard.applications.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 64 KB body cap, before authentication runs. A declared Content-Length over the cap is answered 413 without reading;
 * a streamed body is counted while it is read and fails with {@link BodyTooLargeException}, which the advice maps to 413.
 */
@Component
@Order(BodyLimitFilter.ORDER)
public class BodyLimitFilter extends OncePerRequestFilter {

    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 20;
    public static final long MAX_BODY_BYTES = 64L * 1024;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (request.getContentLengthLong() > MAX_BODY_BYTES) {
            Problems.write(response, 413, "Payload Too Large", "the request body is larger than 64 KB");
            return;
        }
        chain.doFilter(new LimitedRequest(request), response);
    }

    /** The exception a streamed body raises past the cap; Spring wraps it in HttpMessageNotReadableException. */
    public static final class BodyTooLargeException extends IOException {
        public BodyTooLargeException() {
            super("request body exceeds 64 KB");
        }
    }

    private static final class LimitedRequest extends HttpServletRequestWrapper {

        LimitedRequest(HttpServletRequest request) {
            super(request);
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            ServletInputStream source = super.getInputStream();
            return new ServletInputStream() {
                private long count;

                @Override
                public int read() throws IOException {
                    int b = source.read();
                    if (b >= 0 && ++count > MAX_BODY_BYTES) {
                        throw new BodyTooLargeException();
                    }
                    return b;
                }

                @Override
                public int read(byte[] buffer, int offset, int length) throws IOException {
                    int n = source.read(buffer, offset, length);
                    if (n > 0) {
                        count += n;
                        if (count > MAX_BODY_BYTES) {
                            throw new BodyTooLargeException();
                        }
                    }
                    return n;
                }

                @Override
                public boolean isFinished() {
                    return source.isFinished();
                }

                @Override
                public boolean isReady() {
                    return source.isReady();
                }

                @Override
                public void setReadListener(ReadListener listener) {
                    source.setReadListener(listener);
                }
            };
        }

        @Override
        public BufferedReader getReader() throws IOException {
            return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }
    }
}
