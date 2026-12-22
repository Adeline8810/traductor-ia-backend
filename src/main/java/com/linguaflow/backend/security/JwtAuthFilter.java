package com.linguaflow.backend.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.List;

@Component
public class JwtAuthFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger(JwtAuthFilter.class);
    static final String AUTH_FAILURE_REASON = JwtAuthFilter.class.getName() + ".failureReason";

    private final JwtService jwtService;

    public JwtAuthFilter(JwtService jwtService) {
        this.jwtService = jwtService;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        String header = request.getHeader("Authorization");
        if (header != null && header.startsWith("Bearer ")) {
            String token = header.substring(7);
            if (jwtService.isValid(token) && SecurityContextHolder.getContext().getAuthentication() == null) {
                String email = jwtService.extractEmail(token);
                var auth = new UsernamePasswordAuthenticationToken(
                        email, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
                SecurityContextHolder.getContext().setAuthentication(auth);
                if (request.getRequestURI().startsWith("/api/auth/session")
                        || request.getRequestURI().startsWith("/api/translate/audio")
                        || request.getRequestURI().startsWith("/api/video-dubbing")) {
                    log.info("Authenticated request {} {} with a valid Bearer token", request.getMethod(), request.getRequestURI());
                }
            } else if (!jwtService.isValid(token)) {
                String reason = jwtService.invalidReason(token);
                request.setAttribute(AUTH_FAILURE_REASON, reason);
                log.warn("Rejected invalid/expired JWT for {} {}: {}", request.getMethod(), request.getRequestURI(), reason);
            }
        } else if (request.getRequestURI().startsWith("/api/auth/session")
                || request.getRequestURI().startsWith("/api/translate/audio")
                || request.getRequestURI().startsWith("/api/video-dubbing")) {
            request.setAttribute(AUTH_FAILURE_REASON, "No se recibió un token Bearer en la petición.");
            log.warn("Missing Bearer token for {} {}", request.getMethod(), request.getRequestURI());
        }
        filterChain.doFilter(request, response);
    }
}
