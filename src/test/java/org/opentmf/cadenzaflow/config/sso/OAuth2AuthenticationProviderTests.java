package org.opentmf.cadenzaflow.config.sso;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.List;
import org.cadenzaflow.bpm.engine.ProcessEngine;
import org.cadenzaflow.bpm.engine.rest.security.auth.AuthenticationResult;
import org.cadenzaflow.bpm.webapp.impl.security.auth.AuthenticationUtil;
import org.cadenzaflow.bpm.webapp.impl.security.auth.Authentications;
import org.cadenzaflow.bpm.webapp.impl.security.auth.UserAuthentication;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.opentmf.cadenzaflow.LogLines;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.jwt.Jwt;

class OAuth2AuthenticationProviderTests {

  private final OAuth2AuthenticationProvider provider = new OAuth2AuthenticationProvider();
  private final MockHttpServletRequest request = new MockHttpServletRequest();
  private final ProcessEngine engine = mock(ProcessEngine.class, RETURNS_DEEP_STUBS);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

  @BeforeEach
  void everyUserIsInTheDirectory() {
    RefusedLogins.install(new RefusedLogins(registry));
    when(engine.getName()).thenReturn("default");
    when(engine.getIdentityService().createUserQuery().userId(anyString()).count())
        .thenReturn(1L);
  }

  @AfterEach
  void clearSecurityContext() {
    SecurityContextHolder.clearContext();
    RefusedLogins.install(RefusedLogins.NONE);
  }

  @Test
  void unauthenticatedWithoutSecurityContext() {
    AuthenticationResult result = provider.extractAuthenticatedUser(request, engine);
    assertFalse(result.isAuthenticated());
  }

  @Test
  void unauthenticatedForNonOAuth2Authentication() {
    SecurityContextHolder.getContext()
        .setAuthentication(new TestingAuthenticationToken("gokhan", "n/a"));

    AuthenticationResult result = provider.extractAuthenticatedUser(request, engine);
    assertFalse(result.isAuthenticated());
  }

  @Test
  void unauthenticatedForOAuth2TokenWithoutUserName() {
    authenticate("");

    AuthenticationResult result = provider.extractAuthenticatedUser(request, engine);
    assertFalse(result.isAuthenticated());
  }

  @Test
  void authenticatedUserIdIsTakenFromOAuth2Token() {
    authenticate("gokhan");

    AuthenticationResult result = provider.extractAuthenticatedUser(request, engine);
    assertTrue(result.isAuthenticated());
    assertEquals("gokhan", result.getAuthenticatedUser());
  }

  /** CF-SHARED-CALLBACK-3: a session opened by POST /app/login-with-token. */
  @Test
  void authenticatedUserIdIsTakenFromABearerSession() {
    Jwt jwt = Jwt.withTokenValue("token")
        .header("alg", "RS256")
        .claim("email", "gokhan@example.test")
        .issuedAt(Instant.now())
        .expiresAt(Instant.now().plusSeconds(300))
        .build();
    SecurityContextHolder.getContext().setAuthentication(new BearerSessionAuthentication(
        jwt, "gokhan@example.test", List.of(), new BearerSessionDetails(null, Instant.now())));

    AuthenticationResult result = provider.extractAuthenticatedUser(request, engine);
    assertTrue(result.isAuthenticated());
    assertEquals("gokhan@example.test", result.getAuthenticatedUser());
  }

  /**
   * OPENTMF-CADENZAFLOW-UNKNOWN-DIRECTORY-USER-401-1: a signed-in user the identity provider
   * does not know is unsuccessful (the webapp answers 401), instead of reaching the webapp's
   * own lookup, which would NPE into a 500.
   */
  @Test
  void aUserUnknownToTheDirectoryIsUnauthenticated() {
    when(engine.getIdentityService().createUserQuery().userId("stranger").count())
        .thenReturn(0L);
    authenticate("stranger");

    try (LogLines lines = LogLines.capture(OAuth2AuthenticationProvider.class)) {
      assertFalse(provider.extractAuthenticatedUser(request, engine).isAuthenticated());
      lines.assertLine(Level.WARN,
          "Signed-in user '{}' is not in the engine's identity provider");
    }
    assertEquals(1.0, unknownUsers(), "the unknown user is counted once");
  }

  @Test
  void anUnknownUserWithNoCounterInstalledIsStillUnauthenticated() {
    RefusedLogins.install(RefusedLogins.NONE);
    when(engine.getIdentityService().createUserQuery().userId("stranger").count())
        .thenReturn(0L);
    authenticate("stranger");

    assertFalse(provider.extractAuthenticatedUser(request, engine).isAuthenticated());
    assertEquals(0.0, unknownUsers(), "nothing is counted when no counter is installed");
  }

  /** A session whose webapp authentication already names the user skips the lookup. */
  @Test
  void aKnownSessionUserIsNotLookedUpAgain() {
    MockHttpSession session = new MockHttpSession();
    Authentications authentications = AuthenticationUtil.getAuthsFromSession(session);
    authentications.addOrReplace(new UserAuthentication("gokhan", "default"));
    request.setSession(session);
    when(engine.getIdentityService().createUserQuery().userId("gokhan").count())
        .thenReturn(0L);
    authenticate("gokhan");

    assertTrue(provider.extractAuthenticatedUser(request, engine).isAuthenticated());
    assertEquals(0.0, unknownUsers(), "a known user is no refusal");
  }

  private double unknownUsers() {
    return registry.get(RefusedLogins.METER)
        .tag(RefusedLogins.REASON_TAG, RefusedLogins.Reason.UNKNOWN_USER.tag()).counter().count();
  }

  private void authenticate(String name) {
    OAuth2AuthenticationToken token = mock(OAuth2AuthenticationToken.class);
    when(token.getName()).thenReturn(name);
    SecurityContextHolder.getContext().setAuthentication(token);
  }
}
