package com.tap.auth;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import com.tap.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * Issues and verifies HS256 access tokens. Logout adds the token id to a Redis deny-list
 * that lives exactly as long as the token would have.
 */
@Service
public class JwtService {

    private static final Logger log = LoggerFactory.getLogger(JwtService.class);
    private static final String ISSUER = "tap";
    private static final String REVOKED_PREFIX = "revoked-jwt:";

    private final SecretKey key;
    private final JwtEncoder encoder;
    private final JwtDecoder decoder;
    private final Duration ttl;
    private final StringRedisTemplate redis;

    public JwtService(AppProperties props, StringRedisTemplate redis) {
        byte[] secret = props.security().jwtSecret().getBytes(StandardCharsets.UTF_8);
        if (secret.length < 32) {
            throw new IllegalStateException("app.security.jwt-secret must be at least 32 bytes");
        }
        this.key = new SecretKeySpec(secret, "HmacSHA256");
        this.encoder = new NimbusJwtEncoder(new ImmutableSecret<>(key));
        this.ttl = props.security().jwtTtl();
        this.redis = redis;
        NimbusJwtDecoder nimbus = NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
        nimbus.setJwtValidator(new DelegatingOAuth2TokenValidator<>(JwtValidators.createDefaultWithIssuer(ISSUER),
                revocationValidator()));
        this.decoder = nimbus;
    }

    public JwtDecoder decoder() {
        return decoder;
    }

    public IssuedToken issue(UUID userId, String email, String role) {
        Instant now = Instant.now();
        Instant exp = now.plus(ttl);
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(ISSUER)
                .subject(userId.toString())
                .id(UUID.randomUUID().toString())
                .issuedAt(now)
                .expiresAt(exp)
                .claim("email", email)
                .claim("role", role)
                .build();
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        String token = encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
        return new IssuedToken(token, exp);
    }

    public void revoke(Jwt jwt) {
        Instant exp = jwt.getExpiresAt();
        if (exp == null || jwt.getId() == null) {
            return;
        }
        Duration remaining = Duration.between(Instant.now(), exp);
        if (!remaining.isNegative() && !remaining.isZero()) {
            redis.opsForValue().set(REVOKED_PREFIX + jwt.getId(), "1", remaining);
        }
    }

    private OAuth2TokenValidator<Jwt> revocationValidator() {
        return jwt -> {
            try {
                if (jwt.getId() != null && Boolean.TRUE.equals(redis.hasKey(REVOKED_PREFIX + jwt.getId()))) {
                    return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "Token revoked", null));
                }
            } catch (RuntimeException e) {
                // Redis outage: tokens stay valid until expiry rather than locking everyone out.
                log.warn("Token revocation check unavailable: {}", e.getMessage());
            }
            return OAuth2TokenValidatorResult.success();
        };
    }

    public record IssuedToken(String token, Instant expiresAt) {
    }
}
