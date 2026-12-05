package jobboard.applications.config;

import jobboard.applications.web.SecurityHandlers;
import java.nio.file.Path;
import java.security.interfaces.RSAPublicKey;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    /** Public paths that never read a bearer token. */
    private static final Set<String> NO_TOKEN_PATHS = Set.of("/health", "/metrics");

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http.csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(
                        org.springframework.security.config.http.SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/health", "/metrics").permitAll()
                        // Role gating before any body is read: a wrong role is 403 without touching the request body.
                        .requestMatchers(HttpMethod.POST, "/").hasRole("CANDIDATE")
                        .requestMatchers(HttpMethod.GET, "/").hasRole("CANDIDATE")
                        .requestMatchers(HttpMethod.POST, "/{id}/withdraw").hasRole("CANDIDATE")
                        .requestMatchers(HttpMethod.POST, "/{id}/decision").hasRole("RECRUITER")
                        .anyRequest().authenticated())
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(SecurityHandlers.ENTRY_POINT)
                        .accessDeniedHandler(SecurityHandlers.ACCESS_DENIED))
                .oauth2ResourceServer(oauth -> oauth
                        // /health and /metrics are public: an invalid Authorization header there must not be a 401.
                        .bearerTokenResolver(request -> NO_TOKEN_PATHS.contains(request.getRequestURI())
                                ? null : new DefaultBearerTokenResolver().resolve(request))
                        .authenticationEntryPoint(SecurityHandlers.ENTRY_POINT)
                        .accessDeniedHandler(SecurityHandlers.ACCESS_DENIED)
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(roleAuthorities())));
        return http.build();
    }

    /** RS256 only (the decoder is bound to it); exp, iss, aud, sub and role are checked by JwtValidators. */
    @Bean
    public JwtDecoder jwtDecoder(@Value("${app.jwt.public-key-file:}") String publicKeyFile) {
        if (publicKeyFile.isBlank()) {
            throw new IllegalStateException(
                    "JWT_PUBLIC_KEY_FILE is not set; the service refuses to start without a token verification key");
        }
        RSAPublicKey key = JwtKeyLoader.load(Path.of(publicKeyFile));
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey(key)
                .signatureAlgorithm(SignatureAlgorithm.RS256)
                .build();
        decoder.setJwtValidator(JwtValidators.standard());
        return decoder;
    }

    /** The role claim becomes the authority ROLE_CANDIDATE or ROLE_RECRUITER for @PreAuthorize and hasRole. */
    private static JwtAuthenticationConverter roleAuthorities() {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(jwt -> List.of(
                new SimpleGrantedAuthority("ROLE_" + jwt.getClaimAsString("role").toUpperCase(java.util.Locale.ROOT))));
        return converter;
    }
}
