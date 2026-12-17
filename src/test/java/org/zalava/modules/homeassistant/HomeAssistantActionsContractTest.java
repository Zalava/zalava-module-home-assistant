package org.zalava.modules.homeassistant;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.zalava.api.ZalavaOperationResult;
import org.zalava.api.testing.ConfigFixture;
import org.zalava.api.testing.ModuleContractKit;
import org.zalava.api.testing.ProviderFixture;
import tools.jackson.databind.json.JsonMapper;

/** Local HTTP fixtures exercise only the built artifact, never household devices. */
class HomeAssistantActionsContractTest {
  private static final String MODULE = "zalava-module-home-assistant";
  private static final JsonMapper JSON = new JsonMapper();
  private static final String CATALOG =
      """
      [{"domain":"light","services":{"turn_on":{"description":"Turn on",
        "target":{"entity":[{"domain":"light"}]},
        "fields":{"brightness":{"selector":{"number":{"min":0,"max":255}}},
                  "transition":{"required":true,"selector":{"number":{}}},
                  "flash":{"selector":{"boolean":{}}},
                  "name":{"selector":{"text":{}}}}}}}]
      """;
  private HttpServer server;
  private ExecutorService executor;
  private ModuleContractKit kit;
  private ProviderFixture providers;
  private final AtomicReference<String> catalog = new AtomicReference<>(CATALOG);
  private final AtomicReference<String> state =
      new AtomicReference<>("{\"entity_id\":\"light.room\",\"state\":\"off\"}");
  private final AtomicReference<String> states = new AtomicReference<>("[]");
  private final AtomicReference<String> response = new AtomicReference<>("[]");
  private final AtomicInteger status = new AtomicInteger(200);
  private final AtomicInteger posts = new AtomicInteger();
  private final AtomicReference<String> posted = new AtomicReference<>();
  private final AtomicReference<String> uri = new AtomicReference<>();
  private final AtomicReference<String> authorization = new AtomicReference<>();
  private final Map<String, String> stateOverrides = new ConcurrentHashMap<>();
  private volatile boolean stallBody;
  private volatile boolean stallHeaders;

  @BeforeEach
  void open() throws Exception {
    kit =
        ModuleContractKit.load(
            Path.of(System.getProperty("module.artifact")),
            List.of(),
            MODULE,
            System.getProperty("module.version"));
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    executor = Executors.newVirtualThreadPerTaskExecutor();
    server.setExecutor(executor);
    server.createContext("/api/", this::handle);
    server.start();
    providers = kit.providers(configuration(8192));
  }

  @AfterEach
  void close() throws Exception {
    if (providers != null) {
      providers.close();
    }
    if (server != null) {
      server.stop(0);
    }
    if (executor != null) {
      executor.shutdownNow();
    }
    if (kit != null) {
      kit.close();
    }
  }

  private ConfigFixture configuration(int maximum) {
    return ConfigFixture.empty()
        .factoryConfiguration(
            MODULE,
            "home-assistant",
            Map.of(
                "baseUrl",
                "http://127.0.0.1:" + server.getAddress().getPort(),
                "tokenRef",
                "ha-test",
                "requestTimeoutSeconds",
                1,
                "maxResponseBytes",
                maximum))
        .secrets(MODULE, ref -> Optional.of("private-fixture-token".toCharArray()));
  }

  @Test
  void discoversMetadataThenExecutesAuthenticatedJsonWithoutClaimingPhysicalProof() {
    var discovery = providers.invoke("home-assistant", "home_assistant_actions", Map.of());
    assertThat(discovery.success()).isTrue();
    assertThat(discovery.content().toString())
        .contains("brightness", "Turn on", "light", "turn_on");
    var result = execute(Map.of("flash", true, "name", "Room", "brightness", 200, "transition", 1));
    assertThat(result.success()).isTrue();
    assertThat(result.content())
        .isEqualTo(
            Map.of(
                "domain",
                "light",
                "action",
                "turn_on",
                "statusCode",
                200,
                "accepted",
                true,
                "physicalOutcomeVerified",
                false));
    assertThat(result.metadata())
        .containsEntry(
            "zalava.executionEvidence",
            Map.of(
                "version",
                1,
                "outcome",
                "accepted",
                "summary",
                "Action: light.turn_on\nTarget: light.room\nOther parameters omitted"));
    assertThat(JSON.readTree(posted.get()))
        .isEqualTo(
            JSON.readTree(
                "{\"entity_id\":\"light.room\",\"transition\":1,\"brightness\":200,\"flash\":true,\"name\":\"Room\"}"));
    assertThat(uri.get()).isEqualTo("/api/services/light/turn_on");
    assertThat(authorization.get()).isEqualTo("Bearer private-fixture-token");
    assertThat(posts).hasValue(1);
  }

  @Test
  void resolvesExactLiveNamesAndPreservesAmbiguousCandidates() {
    states.set(
        """
        [
          {"entity_id":"light.first","state":"off","attributes":{"friendly_name":"Luz salón"}},
          {"entity_id":"light.second","state":"unavailable","attributes":{"friendly_name":"Luz salón"}},
          {"entity_id":"switch.first","state":"on","attributes":{"friendly_name":"Luz salón"}},
          {"entity_id":"light.other","state":"on","attributes":{"friendly_name":"Luz salón auxiliar"}}
        ]
        """);
    var result = entities(Map.of("domain", "light", "query", " LUZ SALÓN "));
    assertThat(result.success()).isTrue();
    assertThat(result.content())
        .isEqualTo(
            Map.of(
                "count",
                2,
                "entities",
                List.of(
                    Map.of("entityId", "light.first", "state", "off", "friendlyName", "Luz salón"),
                    Map.of(
                        "entityId",
                        "light.second",
                        "state",
                        "unavailable",
                        "friendlyName",
                        "Luz salón"))));
    assertThat(entityCount(Map.of("query", "LIGHT.FIRST"))).isEqualTo(1);
    assertThat(entityCount(Map.of("query", "Luz"))).isEqualTo(4);
    assertThat(entityCount(Map.of("domain", "light", "query", "luz del salon"))).isEqualTo(3);
    assertThat(entityCount(Map.of("domain", "light", "query", "auxiliar"))).isEqualTo(1);
    assertThat(entityCount(Map.of("query", "inexistente"))).isEqualTo(0);
    assertThat(entityCount(Map.of("domain", "switch"))).isEqualTo(1);
    assertThat(entityCount(Map.of())).isEqualTo(4);
    states.set("[]");
    assertThat(entityCount(Map.of("query", "light.first"))).isEqualTo(0);
    assertThat(posts).hasValue(0);
  }

  @Test
  void filtersBeforeApplyingEntityResultLimit() {
    states.set(
        "["
            + String.join(",", Collections.nCopies(500, "{\"entity_id\":\"sensor.test\"}"))
            + ",{\"entity_id\":\"light.last\"}]");
    providers.close();
    providers = kit.providers(configuration(50_000));
    assertThat(entityCount(Map.of())).isEqualTo(500);
    assertThat(entities(Map.of("domain", "light")).content())
        .isEqualTo(
            Map.of("count", 1, "entities", List.of(Map.of("entityId", "light.last", "state", ""))));
  }

  @Test
  void rejectsInvalidEntityFilters() {
    assertFailure(entities(Map.of("domain", "../light")), "domain filter");
    assertFailure(entities(Map.of("domain", 1)), "domain filter");
    assertFailure(entities(Map.of("query", " ")), "Entity query");
    assertFailure(entities(Map.of("query", "x".repeat(258))), "Entity query");
    assertFailure(entities(Map.of("query", 1)), "Entity query");
    assertThat(posts).hasValue(0);
  }

  @Test
  void validatesSelectValuesAgainstFreshServiceMetadata() {
    selectMetadata(
        """
        {"options":["auto",{"label":"Quiet","value":"quiet_mode"}]}
        """);
    assertFailure(execute(Map.of("effect", "Quiet")), "listed option value");
    assertFailure(execute(Map.of("effect", 1)), "must be text");
    assertThat(execute(Map.of("effect", "auto")).success()).isTrue();
    assertThat(execute(Map.of("effect", "quiet_mode")).success()).isTrue();
    assertThat(JSON.readTree(posted.get()).path("effect").asString()).isEqualTo("quiet_mode");

    selectMetadata(
        """
        {"options":["auto"]}
        """);
    assertFailure(execute(Map.of("effect", "quiet_mode")), "listed option value");

    selectMetadata(
        """
        {"options":["auto"],"multiple":true}
        """);
    assertFailure(execute(Map.of("effect", "auto")), "Multiple select");
    selectMetadata("{}");
    assertFailure(execute(Map.of("effect", "auto")), "no described options");
    selectMetadata("false");
    assertFailure(execute(Map.of("effect", "auto")), "Invalid Home Assistant select metadata");

    selectMetadata(
        """
        {"options":["auto"],"custom_value":true}
        """);
    assertThat(execute(Map.of("effect", "custom")).success()).isTrue();
    assertThat(posts).hasValue(3);
  }

  private void selectMetadata(String select) {
    catalog.set(
        """
        [{"domain":"light","services":{"turn_on":{"fields":{
          "effect":{"selector":{"select":%s}}
        }}}}]
        """
            .formatted(select));
  }

  private int entityCount(Map<String, Object> args) {
    var result = entities(args);
    assertThat(result.success()).isTrue();
    return JSON.valueToTree(result.content()).path("count").asInt();
  }

  private ZalavaOperationResult entities(Map<String, Object> args) {
    return providers.invoke("home-assistant", "home_assistant_entities", args);
  }

  @Test
  void discoversSupportedActionsFilteredByDomainAndDeniesUnsupportedActions() {
    catalog.set(
        """
        [
          {"domain":"custom","services":["run"]},
          {"domain":"switch","services":{"turn_on":{},"custom_toggle":{}}},
          {"domain":"light","services":{"turn_on":{},"flash_custom":{}}}
        ]
        """);
    response.set("{\"changed_states\":[],\"service_response\":{}}");
    var allSupported = providers.invoke("home-assistant", "home_assistant_actions", Map.of());
    assertThat(allSupported.success()).isTrue();
    assertThat(JSON.valueToTree(allSupported.content()).path("count").asInt()).isEqualTo(2);
    var lightOnly =
        providers.invoke("home-assistant", "home_assistant_actions", Map.of("domain", "light"));
    assertThat(lightOnly.success()).isTrue();
    assertThat(JSON.valueToTree(lightOnly.content()).path("count").asInt()).isEqualTo(1);
    assertThat(lightOnly.content().toString()).contains("light").doesNotContain("switch", "custom");
    assertFailure(
        providers.invoke("home-assistant", "home_assistant_actions", Map.of("domain", "../bad")),
        "domain filter");
    var args =
        Map.<String, Object>of(
            "domain", "custom", "action", "run", "entityId", "custom.room", "returnResponse", true);
    assertFailure(invoke(args), "outside the supported action policy");
    assertThat(posts).hasValue(0);
  }

  @Test
  void executesBatchActionWhenPluralEntityIdsAreProvidedAndValidatesInputs() {
    stateOverrides.put("light.first", "{\"entity_id\":\"light.first\",\"state\":\"off\"}");
    stateOverrides.put("light.second", "{\"entity_id\":\"light.second\",\"state\":\"off\"}");
    var result =
        invoke(
            Map.of(
                "domain",
                "light",
                "action",
                "turn_on",
                "entityIds",
                List.of("light.first", "light.second"),
                "serviceData",
                Map.of("transition", 1)));
    assertThat(result.success()).isTrue();
    assertThat(JSON.readTree(posted.get()).path("entity_id"))
        .isEqualTo(JSON.valueToTree(List.of("light.first", "light.second")));
    assertThat(result.metadata().get("zalava.executionEvidence").toString())
        .contains("Target: light.first, light.second");

    assertFailure(
        invoke(
            Map.of(
                "domain",
                "light",
                "action",
                "turn_on",
                "entityId",
                "light.first",
                "entityIds",
                List.of("light.second"))),
        "not both");
    assertFailure(
        invoke(Map.of("domain", "light", "action", "turn_on", "entityIds", List.of())), "1 to 10");
    assertFailure(
        invoke(
            Map.of(
                "domain",
                "light",
                "action",
                "turn_on",
                "entityIds",
                Collections.nCopies(11, "light.first"))),
        "1 to 10");
    assertFailure(
        invoke(
            Map.of(
                "domain",
                "light",
                "action",
                "turn_on",
                "entityIds",
                List.of("light.first", "light.first"))),
        "duplicate");
    assertFailure(
        invoke(
            Map.of("domain", "light", "action", "turn_on", "entityIds", List.of("switch.first"))),
        "action domain");
    stateOverrides.put(
        "light.second", "{\"entity_id\":\"light.second\",\"state\":\"unavailable\"}");
    assertFailure(
        invoke(
            Map.of(
                "domain",
                "light",
                "action",
                "turn_on",
                "entityIds",
                List.of("light.first", "light.second"),
                "serviceData",
                Map.of("transition", 1))),
        "Target entity is unavailable");
    assertThat(posts).hasValue(1);
  }

  @Test
  void revalidatesPreviouslyDiscoveredActionsBeforePosting() {
    assertThat(providers.invoke("home-assistant", "home_assistant_actions", Map.of()).success())
        .isTrue();
    catalog.set("[]");
    assertFailure(execute(Map.of("transition", 1)), "no longer available");
    assertThat(posts).hasValue(0);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{}",
        "null",
        "",
        "not-json",
        "[{\"domain\":\"../escape\",\"services\":{}}]",
        "[{\"domain\":\"light\",\"services\":false}]",
        "[{\"domain\":\"light\",\"services\":{\"turn_on\":null}}]",
        "[{\"domain\":\"light\",\"services\":{\"../escape\":{}}}]"
      })
  void rejectsInvalidDiscoveryWithoutDispatch(String value) {
    catalog.set(value);
    assertFailure(execute(Map.of("transition", 1)), "");
    assertThat(posts).hasValue(0);
  }

  @Test
  void rejectsMalformedAndUnscopableArgumentsBeforeDispatch() {
    for (Map<String, Object> change :
        List.of(
            Map.<String, Object>of("domain", "http://other"),
            Map.<String, Object>of("action", "../turn_on"),
            Map.<String, Object>of("entityId", "all"),
            Map.<String, Object>of("entityId", List.of("light.room")),
            Map.<String, Object>of("entityId", "light.room,light.other"),
            Map.<String, Object>of("entityId", "switch.room"),
            Map.<String, Object>of("returnResponse", "yes"),
            Map.<String, Object>of("url", "http://other"),
            Map.<String, Object>of("serviceData", List.of()),
            Map.<String, Object>of(
                "serviceData", Map.of("transition", 1, "name", "x".repeat(60_001))))) {
      Map<String, Object> args = arguments(Map.of("transition", 1));
      args.putAll(change);
      assertFailure(invoke(args), "");
    }
    assertFailure(invoke(Map.of()), "Invalid domain");
    Map<String, Object> missingTarget = arguments(Map.of("transition", 1));
    missingTarget.remove("entityId");
    assertFailure(invoke(missingTarget), "explicit entityId");
    assertThat(posts).hasValue(0);
  }

  @Test
  void validatesRequiredFieldsTypesAndTargetOverrides() {
    for (String target :
        List.of("entity_id", "area_id", "device_id", "floor_id", "label_id", "target")) {
      assertFailure(execute(Map.of("transition", 1, target, "all")), "single explicit target");
    }
    assertFailure(execute(Map.of()), "required");
    assertFailure(execute(Map.of("transition", "one")), "numeric");
    assertFailure(execute(Map.of("transition", 1, "flash", 1)), "boolean");
    assertFailure(execute(Map.of("transition", 1, "name", 1)), "text");
    assertFailure(execute(Map.of("transition", 1, "name", Map.of("value", "room"))), "scalar");
    assertFailure(execute(Map.of("transition", 1, "brightness", -1)), "minimum");
    assertFailure(execute(Map.of("transition", 1, "brightness", 256)), "maximum");
    assertFailure(execute(Map.of("transition", 1, "unknown", 1)), "undescribed");
    Map<String, Object> nullValue = new HashMap<>();
    nullValue.put("transition", null);
    assertFailure(execute(nullValue), "null");
    assertThat(posts).hasValue(0);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"entity_id\":\"light.other\"}",
        "{\"entity_id\":\"light.room\",\"state\":\"unavailable\"}",
        "{\"entity_id\":\"light.room\",\"state\":\"unknown\"}"
      })
  void rejectsMissingAndUnavailableTargets(String value) {
    state.set(value);
    assertFailure(execute(Map.of("transition", 1)), "Target entity");
    assertThat(posts).hasValue(0);
  }

  @ParameterizedTest
  @ValueSource(ints = {301, 400, 401, 403, 404, 500})
  void reportsSafeHttpFailureWithoutRetryingOrReflectingErrorBody(int code) {
    status.set(code);
    response.set("private-fixture-token raw HA error");
    assertFailure(execute(Map.of("transition", 1)), "HTTP " + code);
    assertThat(posts).hasValue(1);
  }

  @Test
  void boundsResponseAndDiscoveryBodies() throws Exception {
    response.set("x".repeat(10_000));
    assertFailure(execute(Map.of("transition", 1)), "outcome may be unknown");
    assertThat(posts).hasValue(1);
    catalog.set("x".repeat(10_000));
    assertFailure(execute(Map.of("transition", 1)), "request failed");
    assertThat(posts).hasValue(1);
  }

  @ParameterizedTest
  @ValueSource(strings = {"not-json", "{}", "null"})
  void treatsMalformedSuccessfulPostResponsesAsUncertain(String body) {
    response.set(body);
    assertFailure(execute(Map.of("transition", 1)), "outcome may be unknown");
    assertThat(posts).hasValue(1);
  }

  @Test
  void requiresTheLegacyExplicitEntityField() {
    catalog.set(
        "[{\"domain\":\"light\",\"services\":{\"turn_on\":{\"fields\":{\"entity_id\":{\"required\":true}}}}}]");
    assertThat(execute(Map.of()).success()).isTrue();
    assertFailure(invoke(Map.of("domain", "light", "action", "turn_on")), "explicit entityId");
    assertThat(posts).hasValue(1);
  }

  @Test
  void capsCatalogEntries() {
    catalog.set(
        "[{\"domain\":\"custom\",\"services\":["
            + String.join(",", Collections.nCopies(2001, "\"run\""))
            + "]}]");
    // Raise the byte cap so this specifically exercises the catalog count bound.
    providers.close();
    providers = kit.providers(configuration(50_000));
    assertFailure(execute(Map.of("transition", 1)), "discovery exceeds");
  }

  @Test
  void timesOutEvenAfterHeadersHaveArrived() {
    stallBody = true;
    long start = System.nanoTime();
    assertFailure(execute(Map.of("transition", 1)), "outcome may be unknown");
    assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(4000);
    assertThat(posts).hasValue(1);
  }

  @Test
  void timesOutBeforeHeadersWithoutAutomaticRetry() {
    stallHeaders = true;
    assertFailure(execute(Map.of("transition", 1)), "outcome may be unknown");
    assertThat(posts).hasValue(1);
  }

  private ZalavaOperationResult execute(Map<String, Object> data) {
    return invoke(arguments(data));
  }

  private Map<String, Object> arguments(Map<String, Object> data) {
    return new HashMap<>(
        Map.of(
            "domain", "light", "action", "turn_on", "entityId", "light.room", "serviceData", data));
  }

  private ZalavaOperationResult invoke(Map<String, Object> args) {
    return providers.invoke("home-assistant", "home_assistant_execute_action", args);
  }

  private void assertFailure(ZalavaOperationResult result, String fragment) {
    assertThat(result.success()).isFalse();
    assertThat(result.content().toString())
        .contains(fragment)
        .doesNotContain("private-fixture-token", "raw HA error");
  }

  private void handle(HttpExchange exchange) throws IOException {
    String path = exchange.getRequestURI().getPath();
    if ("/api/services".equals(path)) {
      respond(exchange, 200, catalog.get());
      return;
    }
    if ("/api/states".equals(path)) {
      assertThat(exchange.getRequestMethod()).isEqualTo("GET");
      respond(exchange, 200, states.get());
      return;
    }
    if (path.startsWith("/api/states/")) {
      String entityId = path.substring("/api/states/".length());
      respond(exchange, 200, stateOverrides.getOrDefault(entityId, state.get()));
      return;
    }
    assertThat(exchange.getRequestMethod()).isEqualTo("POST");
    assertThat(exchange.getRequestHeaders().getFirst("Content-Type")).isEqualTo("application/json");
    posts.incrementAndGet();
    posted.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    uri.set(exchange.getRequestURI().toString());
    authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
    if (stallHeaders) {
      pause();
    }
    if (stallBody) {
      exchange.sendResponseHeaders(200, 0);
      exchange.getResponseBody().write('[');
      exchange.getResponseBody().flush();
      pause();
      exchange.close();
      return;
    }
    exchange
        .getResponseHeaders()
        .set("Location", "http://127.0.0.1:" + server.getAddress().getPort() + "/api/redirected");
    respond(exchange, status.get(), response.get());
  }

  private static void pause() {
    try {
      Thread.sleep(5000);
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
    }
  }

  private static void respond(HttpExchange exchange, int code, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.sendResponseHeaders(code, bytes.length);
    try (var output = exchange.getResponseBody()) {
      output.write(bytes);
    }
  }
}
