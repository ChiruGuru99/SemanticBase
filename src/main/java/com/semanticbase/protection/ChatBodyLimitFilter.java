package com.semanticbase.protection;

import com.semanticbase.config.ProtectionProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

@Component
public class ChatBodyLimitFilter extends OncePerRequestFilter {
    private final int maximum;

    public ChatBodyLimitFilter(ProtectionProperties properties) {
        this.maximum = properties.getChat().getMaxRequestBytes();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        if (!request.getRequestURI().equals("/api/chat")
                || !"POST".equalsIgnoreCase(request.getMethod())) {
            chain.doFilter(request, response);
            return;
        }
        if (request.getContentLengthLong() > maximum) {
            reject(response);
            return;
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream(Math.min(maximum, 1024));
        byte[] buffer = new byte[1024];
        int read;
        try (ServletInputStream input = request.getInputStream()) {
            while ((read = input.read(buffer)) != -1) {
                body.write(buffer, 0, read);
                if (body.size() > maximum) {
                    reject(response);
                    return;
                }
            }
        }
        byte[] bytes = body.toByteArray();
        chain.doFilter(new BufferedRequest(request, bytes), response);
    }

    private static void reject(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write(
                "{\"status\":413,\"code\":\"chat_body_too_large\",\"message\":\"Chat request body exceeds the configured limit\"}");
    }

    private static final class BufferedRequest extends HttpServletRequestWrapper {
        private final byte[] body;
        private BufferedRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream delegate = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override public int read() { return delegate.read(); }
                @Override public int read(byte[] bytes, int offset, int length) {
                    return delegate.read(bytes, offset, length);
                }
                @Override public boolean isFinished() { return delegate.available() == 0; }
                @Override public boolean isReady() { return true; }
                @Override public void setReadListener(ReadListener listener) {}
            };
        }

        @Override public int getContentLength() { return body.length; }
        @Override public long getContentLengthLong() { return body.length; }
    }
}
