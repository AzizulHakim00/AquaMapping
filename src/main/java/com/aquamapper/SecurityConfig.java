package com.aquamapper;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseCookie;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationProvider;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy;
import org.springframework.security.web.context.RequestAttributeSecurityContextRepository;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.security.core.annotation.AuthenticationPrincipal;

@Configuration
class SecurityConfig {
    @Bean
    HttpSessionCsrfTokenRepository csrfTokens() {
        return new HttpSessionCsrfTokenRepository();
    }

    @Bean
    JwtDecoder jwtDecoder(Accounts accounts) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(accounts.key())
            .macAlgorithm(MacAlgorithm.HS256).build();
        OAuth2TokenValidator<Jwt> activeLogin = jwt -> {
            if (jwt.getAudience() != null && jwt.getAudience().contains(Accounts.AUDIENCE) && accounts.isActive(jwt.getId())) {
                return OAuth2TokenValidatorResult.success();
            }
            return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "Login is invalid or expired", null));
        };
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
            JwtValidators.createDefaultWithIssuer(Accounts.ISSUER), activeLogin));
        return decoder;
    }

    @Bean
    SecurityFilterChain webSecurity(HttpSecurity http, HttpSessionCsrfTokenRepository csrfTokens, JwtDecoder decoder) throws Exception {
        JwtGrantedAuthoritiesConverter roles = new JwtGrantedAuthoritiesConverter();
        roles.setAuthoritiesClaimName("roles");
        roles.setAuthorityPrefix("ROLE_");
        JwtAuthenticationConverter authentication = new JwtAuthenticationConverter();
        authentication.setJwtGrantedAuthoritiesConverter(roles);
        AuthenticationEntryPoint entryPoint = (request, response, failure) -> {
            if (request.getRequestURI().substring(request.getContextPath().length()).startsWith("/api/")) {
                response.setStatus(401);
                response.setContentType("application/json");
                response.getWriter().write("{\"message\":\"Sign in to continue.\"}");
            } else {
                response.sendRedirect(request.getContextPath() + "/login");
            }
        };
        JwtAuthenticationProvider provider = new JwtAuthenticationProvider(decoder);
        provider.setJwtAuthenticationConverter(authentication);
        // Keep CSRF enabled when authentication arrives automatically in a cookie.
        BearerTokenAuthenticationFilter cookieAuth = new BearerTokenAuthenticationFilter(new ProviderManager(provider));
        cookieAuth.setAuthenticationEntryPoint(entryPoint);
        cookieAuth.setBearerTokenResolver(request -> {
            String path = request.getRequestURI().substring(request.getContextPath().length());
            if (!path.equals("/") && !path.startsWith("/api/") && !path.equals("/sign-out")) {
                return null;
            }
            if (request.getCookies() != null) {
                for (var cookie : request.getCookies()) {
                    if (cookie.getName().equals(Accounts.COOKIE)) {
                        return cookie.getValue();
                    }
                }
            }
            return null;
        });
        return http
            .csrf(csrf -> csrf.csrfTokenRepository(csrfTokens))
            .sessionManagement(session -> session.disable())
            .securityContext(context -> context.securityContextRepository(new RequestAttributeSecurityContextRepository()))
            .requestCache(cache -> cache.disable())
            .logout(logout -> logout.disable())
            .authorizeHttpRequests(auth -> auth
                .requestMatchers("/login", "/assets/**", "/error").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/**").hasRole("OPERATOR")
                .requestMatchers(HttpMethod.GET, "/", "/api/**").authenticated()
                .requestMatchers(HttpMethod.POST, "/sign-out").authenticated()
                .anyRequest().denyAll())
            .exceptionHandling(errors -> errors
                .authenticationEntryPoint(entryPoint)
                .accessDeniedHandler((request, response, denial) -> {
                    response.setStatus(403);
                    response.setContentType("application/json");
                    response.getWriter().write("{\"message\":\"This action requires permission and a valid page session. Refresh the page when needed.\"}");
                }))
            .addFilterBefore(cookieAuth, AnonymousAuthenticationFilter.class)
            .headers(headers -> headers
                .contentSecurityPolicy(csp -> csp.policyDirectives(
                    "default-src 'self'; object-src 'none'; frame-ancestors 'none'; base-uri 'self'; form-action 'self'"))
                .referrerPolicy(policy -> policy.policy(ReferrerPolicy.SAME_ORIGIN)))
            .build();
    }
}

@Component
class Accounts {
    static final String COOKIE = "AQUAMAPPER_AUTH";
    static final String ISSUER = "aquamapper";
    static final String AUDIENCE = "aquamapper-console";
    private static final String OPERATOR = "operator@aquamapper.local";
    private static final String VIEWER = "viewer@aquamapper.local";
    private static final Duration LIFETIME = Duration.ofMinutes(30);
    private static final Logger log = LoggerFactory.getLogger(Accounts.class);
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder();
    private final Cache<String, Boolean> logins = Caffeine.newBuilder()
        .maximumSize(1000).expireAfterWrite(LIFETIME).build();
    private final Cache<String, Integer> attempts = Caffeine.newBuilder()
        .maximumSize(5000).expireAfterWrite(Duration.ofMinutes(1)).build();
    private final SecretKey key;
    private final boolean secureCookies;
    private final String operatorHash;
    private final String viewerHash;

    Accounts(@Value("${aquamapper.secure-cookies}") boolean secureCookies,
             @Value("${server.address}") String bind,
             @Value("${server.ssl.enabled:false}") boolean tlsEnabled,
             @Value("${aquamapper.operator-password}") String operatorPassword,
             @Value("${aquamapper.viewer-password}") String viewerPassword,
             @Value("${aquamapper.jwt-key}") String jwtKey) throws UnknownHostException {
        if ((!secureCookies || !tlsEnabled) && !InetAddress.getByName(bind).isLoopbackAddress()) {
            throw new IllegalStateException("LAN access requires HTTPS and AQUAMAPPER_SECURE_COOKIES=true");
        }
        this.secureCookies = secureCookies;
        byte[] secret = jwtKey.isBlank() ? randomBytes(32) : Base64.getDecoder().decode(jwtKey);
        if (secret.length < 32) {
            throw new IllegalArgumentException("AQUAMAPPER_JWT_KEY must encode at least 32 random bytes");
        }
        key = new SecretKeySpec(secret, "HmacSHA256");
        operatorHash = passwordHash(OPERATOR, operatorPassword);
        viewerHash = passwordHash(VIEWER, viewerPassword);
    }

    private String passwordHash(String account, String configured) {
        if (configured.isBlank()) {
            String generated = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(18));
            if (secureCookies) {
                throw new IllegalStateException("Set the operator and viewer passwords before enabling secure cookies");
            }
            log.info("Local demo sign-in for {} uses temporary password {}", account, generated);
            return passwords.encode(generated);
        }
        if (!validPassword(configured) || configured.length() < 12) {
            throw new IllegalArgumentException("Configured passwords need at least 12 characters and at most 72 UTF-8 bytes");
        }
        return passwords.encode(configured);
    }

    private boolean validPassword(String password) {
        return password.length() <= 72 && password.getBytes(StandardCharsets.UTF_8).length <= 72;
    }

    private static byte[] randomBytes(int size) {
        byte[] bytes = new byte[size];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }

    boolean allowAttempt(String address) {
        return attempts.asMap().compute(address, (key, count) -> count == null ? 1 : Math.min(13, count + 1)) <= 12;
    }

    String roleFor(String email, String password) {
        String hash = VIEWER.equals(email) ? viewerHash : operatorHash;
        if (!validPassword(password) || !passwords.matches(password, hash)) {
            return null;
        }
        if (OPERATOR.equals(email)) {
            return "OPERATOR";
        }
        return VIEWER.equals(email) ? "VIEWER" : null;
    }

    String issue(String subject, String role) throws JOSEException {
        Instant now = Instant.now();
        String id = UUID.randomUUID().toString();
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), new JWTClaimsSet.Builder()
            .subject(subject).issuer(ISSUER).audience(AUDIENCE).jwtID(id)
            .issueTime(Date.from(now)).expirationTime(Date.from(now.plus(LIFETIME)))
            .claim("roles", List.of(role)).build());
        jwt.sign(new MACSigner(key.getEncoded()));
        logins.put(id, true);
        return jwt.serialize();
    }

    ResponseCookie cookie(String token, boolean clearing) {
        return ResponseCookie.from(COOKIE, token)
            .httpOnly(true).secure(secureCookies).sameSite("Strict").path("/")
            .maxAge(clearing ? Duration.ZERO : LIFETIME).build();
    }

    boolean isActive(String id) {
        return id != null && logins.getIfPresent(id) != null;
    }

    void revoke(String id) {
        logins.invalidate(id);
    }

    SecretKey key() {
        return key;
    }
}

@Controller
class Pages {
    private final Accounts accounts;
    private final HttpSessionCsrfTokenRepository csrf;
    private final BoatController boat;
    private final boolean hardwareMode;

    Pages(Accounts accounts, HttpSessionCsrfTokenRepository csrf, BoatController boat, java.util.Optional<Esp32Link> hardware) {
        this.accounts = accounts;
        this.csrf = csrf;
        this.boat = boat;
        this.hardwareMode = hardware.isPresent();
    }

    @GetMapping("/login")
    String login() {
        return "login";
    }

    @PostMapping("/login")
    String signIn(@RequestParam String email, @RequestParam String password, Model model,
                  HttpServletRequest request, HttpServletResponse response) throws JOSEException {
        if (!accounts.allowAttempt(request.getRemoteAddr())) {
            response.setStatus(429);
            model.addAttribute("error", "Too many attempts. Wait a minute before trying again.");
            return "login";
        }
        String normalized = email.strip().toLowerCase(java.util.Locale.ROOT);
        String role = accounts.roleFor(normalized, password);
        if (role == null) {
            response.setStatus(401);
            model.addAttribute("error", "The email or password was incorrect.");
            return "login";
        }
        if (request.getSession(false) != null) {
            request.changeSessionId();
        }
        csrf.saveToken(null, request, response);
        response.addHeader(HttpHeaders.SET_COOKIE, accounts.cookie(accounts.issue(normalized, role), false).toString());
        return "redirect:/";
    }

    @GetMapping("/")
    String dashboard(@AuthenticationPrincipal Jwt jwt, Model model) {
        model.addAttribute("operator", jwt.getClaimAsStringList("roles").contains("OPERATOR"));
        model.addAttribute("hardwareMode", hardwareMode);
        return "dashboard";
    }

    @PostMapping("/sign-out")
    String signOut(@AuthenticationPrincipal Jwt jwt, HttpServletRequest request, HttpServletResponse response) {
        accounts.revoke(jwt.getId());
        boat.userSignedOut(jwt.getId());
        if (request.getSession(false) != null) {
            request.getSession(false).invalidate();
        }
        response.addHeader(HttpHeaders.SET_COOKIE, accounts.cookie("", true).toString());
        return "redirect:/login";
    }
}
