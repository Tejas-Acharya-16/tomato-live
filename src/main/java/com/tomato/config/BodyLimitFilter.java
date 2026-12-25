package com.tomato.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.common.GlobalErrorHandler;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** No request to this API needs more than a few KB, so larger bodies are refused early. */
@Component
@Order(0)
public class BodyLimitFilter extends OncePerRequestFilter {
    static final int MAX_BYTES = 64 * 1024;
    private final ObjectMapper json;

    public BodyLimitFilter(ObjectMapper json) {
        this.json = json;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        if (req.getContentLengthLong() > MAX_BYTES) {
            res.setStatus(413);
            res.setContentType("application/json");
            json.writeValue(res.getWriter(), GlobalErrorHandler.body("PAYLOAD_TOO_LARGE", "Body is over 64 KB"));
            return;
        }
        chain.doFilter(new Limited(req), res);
    }

    /** A chunked request has no Content-Length, so the bytes are counted as they are read. */
    private static final class Limited extends HttpServletRequestWrapper {
        Limited(HttpServletRequest req) {
            super(req);
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            ServletInputStream in = super.getInputStream();
            return new ServletInputStream() {
                private int total;

                @Override
                public int read() throws IOException {
                    int b = in.read();
                    if (b >= 0) count(1);
                    return b;
                }

                @Override
                public int read(byte[] buffer, int off, int len) throws IOException {
                    int n = in.read(buffer, off, len);
                    if (n > 0) count(n);
                    return n;
                }

                private void count(int n) throws IOException {
                    total += n;
                    if (total > MAX_BYTES) throw new IOException("Body is over 64 KB");
                }

                @Override
                public boolean isFinished() {
                    return in.isFinished();
                }

                @Override
                public boolean isReady() {
                    return in.isReady();
                }

                @Override
                public void setReadListener(ReadListener listener) {
                    in.setReadListener(listener);
                }
            };
        }
    }
}
