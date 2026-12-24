package io.proofofdeletion.server.auth;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import io.proofofdeletion.server.ApiException;
import io.proofofdeletion.server.ServerProperties;
import io.proofofdeletion.server.db.Tenant;
import io.proofofdeletion.server.workspace.Workspaces;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api")
class AccountController {

    record Signup(String email, String password, String workspace) {
    }

    record Login(String email, String password) {
    }

    record Membership(UUID id, String name, String role) {
    }

    record Me(String email, List<Membership> workspaces) {
    }

    private final JdbcClient jdbc;
    private final PasswordEncoder passwords;
    private final AuthenticationManager authentication;
    private final SecurityContextRepository contexts;
    private final LoginLimiter limiter;
    private final Workspaces workspaces;
    private final Tenant tenant;
    private final ServerProperties properties;

    AccountController(JdbcClient jdbc, PasswordEncoder passwords, AuthenticationManager authentication,
                      SecurityContextRepository contexts, LoginLimiter limiter, Workspaces workspaces, Tenant tenant,
                      ServerProperties properties) {
        this.jdbc = jdbc;
        this.passwords = passwords;
        this.authentication = authentication;
        this.contexts = contexts;
        this.limiter = limiter;
        this.workspaces = workspaces;
        this.tenant = tenant;
        this.properties = properties;
    }

    /** Lets the web app fetch its CSRF cookie and learn whether signup is open, before anyone is signed in. */
    @GetMapping("/session")
    Map<String, Boolean> session(@AuthenticationPrincipal Account account) {
        return Map.of("signedIn", account != null, "openSignup", properties.openSignup());
    }

    /** A new account starts with a workspace of its own. */
    @PostMapping("/signup")
    @ResponseStatus(HttpStatus.CREATED)
    void signup(@RequestBody Signup signup, HttpServletRequest request, HttpServletResponse response) {
        if (!properties.openSignup()) {
            throw ApiException.forbidden("Signup is closed on this server");
        }
        String email = signup.email() == null ? "" : signup.email().strip().toLowerCase(Locale.ROOT);
        if (!email.matches("[^@\\s]{1,100}@[^@\\s]{1,150}")) {
            throw ApiException.badRequest("That is not an email address");
        }
        if (signup.password() == null || signup.password().length() < 10 || signup.password().length() > 72) {
            throw ApiException.badRequest("Use a password of 10 to 72 characters");
        }
        limiter.signup(request.getRemoteAddr());
        var id = UUID.randomUUID();
        try {
            jdbc.sql("INSERT INTO account (id, email, password_hash) VALUES (?, ?, ?)")
                    .params(id, email, passwords.encode(signup.password())).update();
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("There is already an account for that address");
        }
        workspaces.create(id, signup.workspace());
        login(new Login(email, signup.password()), request, response);
    }

    @PostMapping("/login")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void login(@RequestBody Login login, HttpServletRequest request, HttpServletResponse response) {
        String email = login.email() == null ? "" : login.email().strip().toLowerCase(Locale.ROOT);
        limiter.check(email, request.getRemoteAddr());
        try {
            var result = authentication.authenticate(
                    UsernamePasswordAuthenticationToken.unauthenticated(email, login.password()));
            if (request.getSession(false) != null) {
                request.changeSessionId();   // a session ID fixed before signing in is worth nothing after
            }
            var context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(result);
            contexts.saveContext(context, request, response);
            limiter.succeeded(email);
        } catch (AuthenticationException e) {
            limiter.failed(email, request.getRemoteAddr());
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Wrong email or password");
        }
    }

    @GetMapping("/me")
    Me me(@AuthenticationPrincipal Account account) {
        var memberships = tenant.asAccount(account.id(), () -> jdbc.sql("""
                        SELECT w.id, w.name, m.role FROM member m JOIN workspace w ON w.id = m.workspace_id
                         WHERE m.account_id = ? ORDER BY w.created_at
                        """)
                .param(account.id())
                .query((rs, row) -> new Membership(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)))
                .list());
        return new Me(account.getUsername(), memberships);
    }
}
