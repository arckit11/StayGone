package io.proofofdeletion.server.auth;

import java.util.Locale;
import java.util.UUID;

import io.proofofdeletion.server.agent.RunnerAuthFilter;
import io.proofofdeletion.server.agent.Runners;
import io.proofofdeletion.server.ci.CiAuthFilter;
import io.proofofdeletion.server.ci.CiTokens;
import jakarta.servlet.DispatcherType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;

/**
 * People sign in and get a session cookie, with cross-site request protection. Runners sign every request with
 * their own key and have no session.
 */
@Configuration(proxyBeanMethods = false)
class SecurityConfig {

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    UserDetailsService accounts(JdbcClient jdbc) {
        return email -> jdbc.sql("SELECT id, email, password_hash FROM account WHERE email = ?")
                .param(email.strip().toLowerCase(Locale.ROOT))
                .query((rs, row) -> new Account(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)))
                .optional()
                .orElseThrow(() -> new UsernameNotFoundException("No such account"));
    }

    @Bean
    AuthenticationManager authenticationManager(UserDetailsService accounts, PasswordEncoder passwords) {
        var provider = new DaoAuthenticationProvider(accounts);
        provider.setPasswordEncoder(passwords);
        return new ProviderManager(provider);
    }

    @Bean
    SecurityFilterChain security(HttpSecurity http, Runners runners, CiTokens tokens,
                                 SecurityContextRepository contexts)
            throws Exception {
        http.securityContext(context -> context.securityContextRepository(contexts))
                .csrf(csrf -> {
                    csrf.spa();
                    // Neither uses the session cookie, so there is nothing for another site to ride on.
                    csrf.ignoringRequestMatchers("/api/runner/**", "/api/ci/**", "/api/public/**");
                })
                .addFilterBefore(new RunnerAuthFilter(runners), AnonymousAuthenticationFilter.class)
                .addFilterBefore(new CiAuthFilter(tokens), AnonymousAuthenticationFilter.class)
                .headers(headers -> headers.contentSecurityPolicy(policy -> policy.policyDirectives(
                        "default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; "
                                + "frame-ancestors 'none'; base-uri 'self'; form-action 'self'")))
                .authorizeHttpRequests(requests -> requests
                        .dispatcherTypeMatchers(DispatcherType.ERROR, DispatcherType.ASYNC).permitAll()
                        .requestMatchers("/api/signup", "/api/login", "/api/session", "/api/runner/register",
                                "/api/public/**")
                        .permitAll()
                        .requestMatchers("/api/runner/**").hasRole("RUNNER")
                        .requestMatchers("/api/ci/**").hasRole("CI")
                        .requestMatchers("/api/**").authenticated()
                        .anyRequest().permitAll())
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)));
        return http.build();
    }
}
