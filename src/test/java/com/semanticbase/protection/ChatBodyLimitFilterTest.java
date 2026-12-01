package com.semanticbase.protection;

import com.semanticbase.config.ProtectionProperties;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

class ChatBodyLimitFilterTest {

    @Test
    void rejectsOversizedChatBodiesIncludingChunkedRequests() throws ServletException, IOException {
        ProtectionProperties properties = new ProtectionProperties();
        properties.getChat().setMaxRequestBytes(8);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/chat");
        request.setContent("{\"query\":\"1234567890\"}".getBytes());
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        new ChatBodyLimitFilter(properties).doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(response.getContentAsString()).contains("chat_body_too_large");
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void passesBoundedBodiesUnchanged() throws ServletException, IOException {
        ProtectionProperties properties = new ProtectionProperties();
        properties.getChat().setMaxRequestBytes(64);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/chat");
        request.setContent("{\"query\":\"ok\"}".getBytes());
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        new ChatBodyLimitFilter(properties).doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(chain.getRequest()).isNotNull();
        assertThat(request.getContentLength()).isPositive();
    }
}
