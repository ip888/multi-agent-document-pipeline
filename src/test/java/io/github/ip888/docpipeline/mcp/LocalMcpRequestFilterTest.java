package io.github.ip888.docpipeline.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class LocalMcpRequestFilterTest {
    private MockHttpServletRequest request(String host, String origin) {
        var request = new MockHttpServletRequest("POST", "/mcp");
        request.setLocalPort(8080);
        request.addHeader("Host", host);
        if (origin != null) request.addHeader("Origin", origin);
        return request;
    }

    @Test
    void localNativeClientAllowed() throws Exception {
        var req = request("localhost:8080", null);
        var response = new MockHttpServletResponse();
        var chain = mock(FilterChain.class);
        new LocalMcpRequestFilter().doFilter(req, response, chain);
        verify(chain).doFilter(req, response);
    }

    @Test
    void rebindingHostRejected() throws Exception {
        var response = new MockHttpServletResponse();
        var chain = mock(FilterChain.class);
        new LocalMcpRequestFilter().doFilter(request("attacker.example:8080", null), response, chain);
        assertEquals(403, response.getStatus());
        verifyNoInteractions(chain);
    }

    @Test
    void foreignBrowserOriginRejected() throws Exception {
        var response = new MockHttpServletResponse();
        var chain = mock(FilterChain.class);
        new LocalMcpRequestFilter().doFilter(request("127.0.0.1:8080", "https://attacker.example"), response, chain);
        assertEquals(403, response.getStatus());
        verifyNoInteractions(chain);
    }
}
