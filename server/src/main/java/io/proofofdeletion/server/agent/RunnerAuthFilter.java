package io.proofofdeletion.server.agent;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import io.proofofdeletion.server.Crypto;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Checks a runner's signature over method, path, time and body. The server holds only public keys, so nothing
 * stolen from its database can pose as a runner. Not a bean, so that it runs only inside the security chain.
 */
public class RunnerAuthFilter extends OncePerRequestFilter {

    private static final Duration CLOCK_SKEW = Duration.ofSeconds(60);
    private static final int MAX_BODY = 4 * 1024 * 1024;

    private final Runners runners;

    public RunnerAuthFilter(Runners runners) {
        this.runners = runners;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return !path.startsWith("/api/runner/") || path.equals("/api/runner/register");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        byte[] body = request.getInputStream().readNBytes(MAX_BODY + 1);
        if (body.length > MAX_BODY) {
            response.sendError(413);
            return;
        }
        var identity = verify(request, body);
        if (identity == null) {
            response.sendError(401);
            return;
        }
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(identity, null,
                List.of(new SimpleGrantedAuthority("ROLE_RUNNER"))));
        SecurityContextHolder.setContext(context);
        chain.doFilter(replaying(request, body), response);
    }

    private Runners.Identity verify(HttpServletRequest request, byte[] body) {
        String runner = request.getHeader("X-Pod-Runner");
        String time = request.getHeader("X-Pod-Time");
        String signature = request.getHeader("X-Pod-Signature");
        if (runner == null || time == null || signature == null) {
            return null;
        }
        try {
            var sent = Instant.ofEpochMilli(Long.parseLong(time));
            if (Duration.between(sent, Instant.now()).abs().compareTo(CLOCK_SKEW) > 0) {
                return null;
            }
            var identity = runners.find(UUID.fromString(runner)).orElse(null);
            String signed = request.getMethod() + "\n" + request.getRequestURI() + "\n" + time + "\n"
                    + Base64.getEncoder().encodeToString(Crypto.sha256(body));
            return identity != null && Crypto.verify(identity.publicKey(),
                    signed.getBytes(StandardCharsets.UTF_8), signature) ? identity : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** The body has been read to check it, so it is handed on from memory. */
    private static HttpServletRequest replaying(HttpServletRequest request, byte[] body) {
        return new HttpServletRequestWrapper(request) {
            @Override
            public ServletInputStream getInputStream() {
                var bytes = new ByteArrayInputStream(body);
                return new ServletInputStream() {
                    @Override
                    public int read() {
                        return bytes.read();
                    }

                    @Override
                    public int read(byte[] buffer, int offset, int length) {
                        return bytes.read(buffer, offset, length);
                    }

                    @Override
                    public boolean isFinished() {
                        return bytes.available() == 0;
                    }

                    @Override
                    public boolean isReady() {
                        return true;
                    }

                    @Override
                    public void setReadListener(ReadListener listener) {
                        throw new UnsupportedOperationException();
                    }
                };
            }

            @Override
            public BufferedReader getReader() {
                return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
            }
        };
    }
}
