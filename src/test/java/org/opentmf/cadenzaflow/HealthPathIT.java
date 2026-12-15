package org.opentmf.cadenzaflow;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import dasniko.testcontainers.keycloak.KeycloakContainer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * {@code GET /health} on the application port: the status word alone, for consoles that show
 * whether the service is up, behind a token with a read role. The actuator itself stays on the
 * management port.
 *
 * <p>The {@code it} profile authors its own access rules, as any deployment does, so this class
 * reads its {@code GET /health} rule; the image's own rule is pinned by
 * {@code SecurityConfigOwnershipTests}. Tokens are minted in-test, as in
 * {@link IncidentOperationsIT}.
 */
@Testcontainers
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    // application-it.yml switches the management server off; the image runs it on its own
    // port, which is the shape this path is served beside.
    properties = "management.server.port=0")
@ActiveProfiles("it")
class HealthPathIT {

  private static final String AUDIENCE = "it-client";

  @Container
  static final KeycloakContainer KEYCLOAK =
      new KeycloakContainer("keycloak/keycloak:26.4.1")
          .withAdminUsername("admin")
          .withAdminPassword("admin")
          .withRealmImportFile("realm/dsync-realm.json")
          .waitingFor(
              Wait.forHttp("/realms/dsync/.well-known/openid-configuration")
                  .forPort(8080)
                  .withStartupTimeout(ItContainers.STARTUP_TIMEOUT));

  /** Minimal OIDC issuer stand-in: RSA key, file-served JWKS, per-request token minting. */
  static final class TestIssuer {
    final String issuer = "http://issuer.test/realms/it";
    final RSAKey key;
    final String jwkSetUri;

    TestIssuer() {
      try {
        this.key = new RSAKeyGenerator(2048).keyID("it-key").generate();
        Path jwks = Files.createTempFile("jwks", ".json");
        Files.writeString(jwks, new JWKSet(key.toPublicJWK()).toString());
        this.jwkSetUri = jwks.toUri().toString();
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    }

    String mint(String email, List<String> roles) {
      try {
        SignedJWT jwt = new SignedJWT(
            new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(),
            new JWTClaimsSet.Builder()
                .issuer(issuer)
                .subject("subject-id")
                .audience(AUDIENCE)
                .issueTime(Date.from(Instant.now()))
                .expirationTime(Date.from(Instant.now().plusSeconds(300)))
                .claim("email", email)
                .claim("roles", roles)
                .build());
        jwt.sign(new RSASSASigner(key));
        return jwt.serialize();
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    }
  }

  static final TestIssuer ISSUER = new TestIssuer();

  @DynamicPropertySource
  static void registerProps(DynamicPropertyRegistry r) {
    var issuer = String.format("http://%s:%d/realms/dsync",
        KEYCLOAK.getHost(), KEYCLOAK.getMappedPort(8080));
    var admin = String.format("http://%s:%d/admin/realms/dsync",
        KEYCLOAK.getHost(), KEYCLOAK.getMappedPort(8080));
    r.add("plugin.identity.keycloak.keycloak-issuer-url", () -> issuer);
    r.add("plugin.identity.keycloak.keycloak-admin-url", () -> admin);

    // Empty string unsets the single jwk-set-uri; tokens are then trusted per issuers[].
    r.add("opentmf.security.jwk-set-uri", () -> "");
    r.add("opentmf.security.issuers[0].name", () -> "it");
    r.add("opentmf.security.issuers[0].issuer", () -> ISSUER.issuer);
    r.add("opentmf.security.issuers[0].jwk-set-uri", () -> ISSUER.jwkSetUri);
    r.add("opentmf.security.issuers[0].user-claim", () -> "email");
    r.add("opentmf.security.issuers[0].authorities-claim", () -> "roles");
    r.add("opentmf.security.issuers[0].audiences[0]", () -> AUDIENCE);
  }

  @LocalServerPort
  private int port;

  private final HttpClient httpClient = HttpClient.newHttpClient();

  @Test
  void withoutATokenTheHealthStatusIsRefusedWith401() throws Exception {
    assertThat(get("/health", null).statusCode()).isEqualTo(401);
  }

  @Test
  void aTokenWithoutAReadRoleIsRefusedWith403() throws Exception {
    String token = ISSUER.mint("nobody@it.test", List.of("nobody"));
    assertThat(get("/health", "Bearer " + token).statusCode()).isEqualTo(403);
  }

  @Test
  void aReaderTokenGetsTheStatusWordAndNothingElse() throws Exception {
    String token = ISSUER.mint("reader@it.test", List.of("ebu-federation-reader"));
    HttpResponse<String> response = get("/health", "Bearer " + token);
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.body()).isEqualTo("{\"status\":\"UP\"}");
  }

  @Test
  void theActuatorStaysOffTheApplicationPort() throws Exception {
    String token = ISSUER.mint("reader@it.test", List.of("ebu-federation-reader"));
    assertThat(get("/actuator/health", "Bearer " + token).statusCode()).isEqualTo(404);
  }

  private HttpResponse<String> get(String path, String authorization) throws Exception {
    var request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + port + "/cadenzaflow/v1" + path))
        .GET();
    if (authorization != null) {
      request.header("Authorization", authorization);
    }
    return httpClient.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }
}
