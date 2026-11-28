package com.flavors.config;

import com.flavors.contracts.internal.v1.InternalCampaignsV1;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

/**
 * Guards {@code /internal/**} (the proof service calls campaign there). The gateway never routes these paths, so only services on the cluster or compose
 * network can reach them; the shared key is a second lock in case a route is added by mistake. With no key
 * configured the internal API is switched off (503), never open.
 */
@Component
public class InternalApiKeyFilter extends OncePerRequestFilter {

    private final byte[] key;
    private final JsonMapper json;

    public InternalApiKeyFilter(@Value("${flavors.internal.key:}") String internalKey, JsonMapper json) {
        this.key = internalKey.getBytes(StandardCharsets.UTF_8);
        this.json = json;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/internal/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (key.length == 0) {
            reject(request, response, HttpStatus.SERVICE_UNAVAILABLE, "The internal API is not configured.");
            return;
        }
        String presented = request.getHeader(InternalCampaignsV1.KEY_HEADER);
        if (presented == null || !MessageDigest.isEqual(key, presented.getBytes(StandardCharsets.UTF_8))) {
            reject(request, response, HttpStatus.UNAUTHORIZED, "Missing or wrong internal key.");
            return;
        }
        chain.doFilter(request, response);
    }

    private void reject(HttpServletRequest request, HttpServletResponse response, HttpStatus status, String detail)
            throws IOException {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setInstance(URI.create(request.getRequestURI()));
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        json.writeValue(response.getOutputStream(), problem);
    }
}
