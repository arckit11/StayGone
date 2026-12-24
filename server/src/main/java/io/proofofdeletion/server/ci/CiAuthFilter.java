package io.proofofdeletion.server.ci;

import java.io.IOException;
import java.util.List;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/** CI requests carry their token in the Authorization header, and nothing else identifies them. */
public class CiAuthFilter extends OncePerRequestFilter {

    private final CiTokens tokens;

    public CiAuthFilter(CiTokens tokens) {
        this.tokens = tokens;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/api/ci/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        var identity = header == null || !header.startsWith("Bearer ") ? null
                : tokens.find(header.substring("Bearer ".length())).orElse(null);
        if (identity == null) {
            response.sendError(401);
            return;
        }
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(identity, null,
                List.of(new SimpleGrantedAuthority("ROLE_CI"))));
        SecurityContextHolder.setContext(context);
        chain.doFilter(request, response);
    }
}
