package org.zalava.modules.homeassistant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;

class HomeAssistantValidationTest {
  @Test
  void instanceScopeIdentifiesTheEffectiveOriginWithoutUrlCredentials() {
    var basic = HomeAssistantConfiguration.from(Map.of("baseUrl", "http://localhost/"));
    var equivalent =
        HomeAssistantConfiguration.from(
            Map.of("baseUrl", "http://user:password@LOCALHOST:80/path?token=secret"));
    var otherPort = HomeAssistantConfiguration.from(Map.of("baseUrl", "http://localhost:8123/"));
    var otherHost = HomeAssistantConfiguration.from(Map.of("baseUrl", "http://127.0.0.1/"));
    var secure = HomeAssistantConfiguration.from(Map.of("baseUrl", "https://localhost/"));
    assertThat(basic.instanceScope()).matches("sha256:[0-9a-f]{64}");
    assertThat(equivalent.instanceScope()).isEqualTo(basic.instanceScope());
    assertThat(otherPort.instanceScope()).isNotEqualTo(basic.instanceScope());
    assertThat(otherHost.instanceScope()).isNotEqualTo(basic.instanceScope());
    assertThat(secure.instanceScope()).isNotEqualTo(basic.instanceScope());
    assertThat(HomeAssistantConfiguration.from(Map.of("baseUrl", "http://[::1]/")).instanceScope())
        .isEqualTo(
            HomeAssistantConfiguration.from(Map.of("baseUrl", "http://[::1]:80/")).instanceScope());
    assertThat(equivalent.instanceScope())
        .doesNotContain("user", "password", "secret", "localhost");
  }

  @Test
  void rejectsIncompleteMalformedAndUnboundedConfiguration() {
    assertThat(HomeAssistantConfiguration.isConfigured(Map.of())).isFalse();
    assertThat(
            HomeAssistantConfiguration.isConfigured(
                Map.of("baseUrl", "http://localhost", "tokenRef", " ")))
        .isFalse();
    assertThatThrownBy(() -> HomeAssistantConfiguration.from(Map.of()))
        .hasMessageContaining("requires baseUrl");
    for (String uri : new String[] {"not a URI", "http:/missing-host", "ftp://host"}) {
      assertThatThrownBy(() -> HomeAssistantConfiguration.from(Map.of("baseUrl", uri)))
          .isInstanceOf(IllegalArgumentException.class);
    }
    for (Object invalid : new Object[] {0, -1, "ten"}) {
      assertThatThrownBy(
              () ->
                  HomeAssistantConfiguration.from(
                      Map.of("baseUrl", "https://host/", "requestTimeoutSeconds", invalid)))
          .hasMessageContaining("requestTimeoutSeconds");
    }
    var configured =
        HomeAssistantConfiguration.from(
            Map.of("baseUrl", "https://host/", "requestTimeoutSeconds", 3, "maxResponseBytes", 64));
    assertThat(configured.requestTimeout()).hasSeconds(3);
    assertThat(configured.maxResponseBytes()).isEqualTo(64);
  }

  @Test
  void rejectsUnpinnedImagesAndEmptyRevisions() {
    for (String digest : new String[] {null, "short", "A".repeat(64)}) {
      assertThatThrownBy(() -> HomeAssistantManagedService.desiredState(digest, "2026.9.1"))
          .hasMessageContaining("imageDigest");
    }
    for (String revision : new String[] {null, " "}) {
      assertThatThrownBy(() -> HomeAssistantManagedService.desiredState("a".repeat(64), revision))
          .hasMessageContaining("revision");
    }
  }

  @Test
  void matchesAccentsStopWordsPluralsAndSubstrings() {
    assertThat(HomeAssistantNameMatcher.normalize(null)).isEmpty();
    assertThat(HomeAssistantNameMatcher.normalize("  \t ")).isEmpty();
    assertThat(HomeAssistantNameMatcher.normalize("Salón_Techo-2 (Baño)"))
        .isEqualTo("salon techo 2 bano");

    assertThat(HomeAssistantNameMatcher.exactNormalizedMatch("Salón", "salon")).isTrue();
    assertThat(HomeAssistantNameMatcher.exactNormalizedMatch("Salón", null)).isFalse();
    assertThat(HomeAssistantNameMatcher.exactNormalizedMatch("Salón", "salón principal")).isFalse();

    assertThat(HomeAssistantNameMatcher.matchesTokens("Luz salón", "la luz del salón")).isTrue();
    assertThat(HomeAssistantNameMatcher.matchesTokens("Luz salón", "las luces del salón")).isTrue();
    assertThat(HomeAssistantNameMatcher.matchesTokens("Lámpara mesa", "lamparas")).isTrue();
    assertThat(HomeAssistantNameMatcher.matchesTokens("Desk lamp", "lamps")).isTrue();
    assertThat(HomeAssistantNameMatcher.matchesTokens("Livingroom light", "living")).isTrue();
    assertThat(HomeAssistantNameMatcher.matchesTokens("La", "la")).isTrue();

    assertThat(HomeAssistantNameMatcher.matchesTokens("xaby", "ab")).isFalse();
    assertThat(HomeAssistantNameMatcher.matchesTokens("", "luz")).isFalse();
    assertThat(HomeAssistantNameMatcher.matchesTokens("Luz salón", "")).isFalse();
    assertThat(HomeAssistantNameMatcher.matchesTokens("Luz salón", "cocina")).isFalse();
  }
}
