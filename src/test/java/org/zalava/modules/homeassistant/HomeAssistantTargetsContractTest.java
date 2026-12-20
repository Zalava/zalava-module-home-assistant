package org.zalava.modules.homeassistant;

import static org.assertj.core.api.Assertions.assertThat;

import io.undertow.Handlers;
import io.undertow.Undertow;
import io.undertow.websockets.core.AbstractReceiveListener;
import io.undertow.websockets.core.BufferedTextMessage;
import io.undertow.websockets.core.WebSocketChannel;
import io.undertow.websockets.core.WebSockets;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.zalava.api.ZalavaOperationResult;
import org.zalava.api.testing.ConfigFixture;
import org.zalava.api.testing.ModuleContractKit;
import org.zalava.api.testing.ProviderFixture;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class HomeAssistantTargetsContractTest {
  private static final String MODULE = "zalava-module-home-assistant";
  private static final String TOKEN = "private-ws-fixture-token";
  private static final JsonMapper JSON = new JsonMapper();
  private static final String STATES =
      """
      [
        {"entity_id":"light.ceiling","state":"off","attributes":{"friendly_name":"Ceiling"}},
        {"entity_id":"light.desk","state":"on"},
        {"entity_id":"switch.plug","state":"on"}
      ]
      """;
  private Undertow server;
  private ModuleContractKit kit;
  private ProviderFixture providers;
  private final List<JsonNode> commands = new CopyOnWriteArrayList<>();
  private final AtomicInteger stateRequests = new AtomicInteger();
  private final AtomicInteger unexpectedHttpRequests = new AtomicInteger();
  private volatile String areas =
      """
      [{"area_id":"living_room","name":"Salón"}]
      """;
  private volatile String devices =
      """
      [{"id":"abc123","name":"Factory name","name_by_user":"Ceiling lamp"}]
      """;
  private volatile String membership =
      """
      {"id":2,"type":"result","success":true,"result":{
        "referenced_entities":["light.ceiling","switch.plug","light.not_visible"]}}
      """;
  private volatile String authType = "auth_ok";
  private volatile boolean stall;

  @BeforeEach
  void start() {
    var paths =
        Handlers.path()
            .addExactPath(
                "/api/states",
                exchange -> {
                  if (!"GET".equals(exchange.getRequestMethod().toString())
                      || !("Bearer " + TOKEN)
                          .equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.setStatusCode(403).endExchange();
                    return;
                  }
                  stateRequests.incrementAndGet();
                  exchange.getResponseSender().send(STATES);
                })
            .addExactPath(
                "/api/websocket",
                Handlers.websocket(
                    (exchange, channel) -> {
                      channel
                          .getReceiveSetter()
                          .set(
                              new AbstractReceiveListener() {
                                @Override
                                protected void onFullTextMessage(
                                    WebSocketChannel socket, BufferedTextMessage text) {
                                  respond(socket, JSON.readTree(text.getData()));
                                }
                              });
                      channel.resumeReceives();
                      send(channel, Map.of("type", "auth_required"));
                    }));
    server =
        Undertow.builder()
            .addHttpListener(0, "127.0.0.1")
            .setIoThreads(1)
            .setWorkerThreads(2)
            .setHandler(
                exchange -> {
                  String path = exchange.getRequestPath();
                  if (!"/api/states".equals(path) && !"/api/websocket".equals(path)) {
                    unexpectedHttpRequests.incrementAndGet();
                  }
                  paths.handleRequest(exchange);
                })
            .build();
    server.start();
    int port = ((InetSocketAddress) server.getListenerInfo().getFirst().getAddress()).getPort();
    kit =
        ModuleContractKit.load(
            Path.of(System.getProperty("module.artifact")),
            List.of(),
            MODULE,
            System.getProperty("module.version"));
    providers =
        kit.providers(
            ConfigFixture.empty()
                .factoryConfiguration(
                    MODULE,
                    "home-assistant",
                    Map.of(
                        "baseUrl",
                        "http://127.0.0.1:" + port,
                        "tokenRef",
                        "ha-test",
                        "requestTimeoutSeconds",
                        1,
                        "maxResponseBytes",
                        8192))
                .secrets(MODULE, ref -> Optional.of(TOKEN.toCharArray())));
  }

  @AfterEach
  void stop() throws Exception {
    try {
      if (providers != null) {
        providers.close();
      }
      if (kit != null) {
        kit.close();
      }
    } finally {
      if (server != null) {
        server.stop();
      }
    }
  }

  @Test
  void readsOnlyVisibleLiveAreaMembersAndRefreshesEachLookup() {
    var result = entities(Map.of("area", " SALÓN ", "domain", "light"));
    assertThat(result.success()).isTrue();
    assertThat(result.content())
        .isEqualTo(
            Map.of(
                "count",
                1,
                "entities",
                List.of(
                    Map.of(
                        "entityId", "light.ceiling", "state", "off", "friendlyName", "Ceiling"))));
    assertThat(commands)
        .containsExactly(
            JSON.valueToTree(Map.of("type", "auth", "access_token", TOKEN)),
            JSON.valueToTree(Map.of("id", 1, "type", "config/area_registry/list")),
            JSON.valueToTree(
                Map.of(
                    "id",
                    2,
                    "type",
                    "extract_from_target",
                    "target",
                    Map.of("area_id", List.of("living_room")),
                    "primary_entities_only",
                    false)));
    membership =
        """
        {"id":2,"type":"result","success":true,"result":{"referenced_entities":["light.desk"]}}
        """;
    assertThat(entities(Map.of("area", "living_room")).content())
        .isEqualTo(
            Map.of(
                "count", 1, "entities", List.of(Map.of("entityId", "light.desk", "state", "on"))));
    assertThat(stateRequests).hasValue(2);
    assertThat(unexpectedHttpRequests).hasValue(0);
  }

  @Test
  void findsDeviceByUserNameOrIdAndCanCombineWithEntityName() {
    assertThat(entities(Map.of("device", "Ceiling lamp", "query", "ceiling")).content())
        .isEqualTo(
            Map.of(
                "count",
                1,
                "entities",
                List.of(
                    Map.of(
                        "entityId", "light.ceiling", "state", "off", "friendlyName", "Ceiling"))));
    assertThat(commands.get(1).path("type").asString()).isEqualTo("config/device_registry/list");
    assertThat(commands.get(2).path("target"))
        .isEqualTo(JSON.valueToTree(Map.of("device_id", List.of("abc123"))));
    assertThat(entities(Map.of("device", "abc123", "query", "light.not_visible")).content())
        .isEqualTo(Map.of("count", 0, "entities", List.of()));
  }

  @Test
  void rejectsAmbiguousMissingAndInvalidScopeWithoutReturningRegistryData() {
    areas =
        """
        [{"area_id":"one","name":"Room"},{"area_id":"two","name":"Room"}]
        """;
    assertFailure(entities(Map.of("area", "Room")), "Several Home Assistant area entries");
    assertFailure(entities(Map.of("device", "Absent")), "No Home Assistant device matched");
    assertFailure(entities(Map.of("area", "")), "Area filter");
    assertFailure(entities(Map.of("area", "Room", "device", "abc123")), "Choose one");
    assertThat(commands).hasSize(4);
    assertThat(stateRequests).hasValue(0);
  }

  @Test
  void surfacesAuthFailureAndDeadlineWithoutFallingBackToUnfilteredResults() {
    authType = "auth_invalid";
    assertFailure(entities(Map.of("area", "Salón")), "authentication failed");
    authType = "auth_ok";
    stall = true;
    assertFailure(entities(Map.of("area", "Salón")), "exceeded its deadline");
    assertThat(stateRequests).hasValue(0);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "[]",
        "not-json",
        "{\"id\":99,\"type\":\"result\",\"success\":true}",
        "{\"id\":2,\"type\":\"result\",\"success\":false}",
        "{\"id\":2,\"type\":\"result\",\"success\":true}",
        "{\"id\":2,\"type\":\"result\",\"success\":true,\"result\":{\"referenced_entities\":[false]}}"
      })
  void rejectsInvalidTargetMembership(String response) {
    membership = response;
    assertFailure(entities(Map.of("area", "Salón")), "Home Assistant");
    assertThat(stateRequests).hasValue(0);
  }

  @Test
  void resolvesAreasWithAccentsAliasesTokensAndHelpfulNoMatchErrors() {
    areas =
        """
        [
          {"area_id":"living_room","name":"Salón","aliases":["Living room","Estancia"]},
          {"area_id":"master_bedroom","name":"Habitación principal"},
          {"area_id":"kitchen","name":"Cocina"}
        ]
        """;
    assertThat(entities(Map.of("area", "salon", "domain", "light")).content())
        .isEqualTo(
            Map.of(
                "count",
                1,
                "entities",
                List.of(
                    Map.of(
                        "entityId", "light.ceiling", "state", "off", "friendlyName", "Ceiling"))));
    assertThat(entities(Map.of("area", "estancia")).content().toString()).contains("light.ceiling");
    assertThat(entities(Map.of("area", "habitacion")).content().toString())
        .contains("light.ceiling");
    assertThat(entities(Map.of("device", "Factory name")).content().toString())
        .contains("light.ceiling");

    assertFailure(
        entities(Map.of("area", "Garage")),
        "No Home Assistant area matched. Available areas: Salón, Habitación principal, Cocina.");
    areas = "[]";
    assertFailure(
        entities(Map.of("area", "Garage")),
        "No Home Assistant area matched. Search by entity name or use a registry ID.");
  }

  @Test
  void boundsTheWebSocketMessageAndValidatesRegistryShape() {
    areas = "x".repeat(9000);
    assertFailure(entities(Map.of("area", "Salón")), "bounded limit");
    areas = "{}";
    assertFailure(entities(Map.of("area", "Salón")), "Invalid Home Assistant area registry");
    assertThat(stateRequests).hasValue(0);
  }

  @Test
  void hintsOtherDomainsInOneStatesReadAndTreatsNullFiltersAsOmitted() {
    membership =
        """
        {"id":2,"type":"result","success":true,"result":{"referenced_entities":["switch.plug"]}}
        """;
    var hinted = entities(Map.of("area", "Salón", "domain", "light"));
    assertThat(hinted.success()).isTrue();
    @SuppressWarnings("unchecked")
    Map<String, Object> hintedContent = (Map<String, Object>) hinted.content();
    assertThat(hintedContent.get("count")).isEqualTo(0);
    assertThat(hintedContent.get("entities")).isEqualTo(List.of());
    assertThat(hintedContent.get("otherDomains")).isEqualTo(List.of("switch"));
    assertThat(String.valueOf(hintedContent.get("hint"))).contains("switch", "light");
    assertThat(stateRequests).hasValue(1);

    Map<String, Object> withNulls = new HashMap<>();
    withNulls.put("area", "Salón");
    withNulls.put("domain", null);
    withNulls.put("query", null);
    var broadened = entities(withNulls);
    assertThat(broadened.success()).isTrue();
    assertThat(broadened.content())
        .isEqualTo(
            Map.of(
                "count", 1, "entities", List.of(Map.of("entityId", "switch.plug", "state", "on"))));
    assertThat(stateRequests).hasValue(2);
    assertFailure(entities(Map.of("area", "")), "Area filter");
  }

  private ZalavaOperationResult entities(Map<String, Object> arguments) {
    return providers.invoke("home-assistant", "home_assistant_entities", arguments);
  }

  private static void assertFailure(ZalavaOperationResult result, String fragment) {
    assertThat(result.success()).isFalse();
    assertThat(result.content().toString())
        .contains(fragment)
        .doesNotContain(TOKEN, "raw HA error");
  }

  private void respond(WebSocketChannel socket, JsonNode command) {
    commands.add(command);
    switch (command.path("type").asString()) {
      case "auth" -> send(socket, Map.of("type", authType, "message", "raw HA error"));
      case "config/area_registry/list" ->
          send(
              socket,
              Map.of(
                  "id",
                  1,
                  "type",
                  "result",
                  "success",
                  true,
                  "result",
                  areas.startsWith("x") ? areas : JSON.readTree(areas)));
      case "config/device_registry/list" ->
          send(
              socket,
              Map.of("id", 1, "type", "result", "success", true, "result", JSON.readTree(devices)));
      case "extract_from_target" -> {
        if (!stall) {
          WebSockets.sendText(membership, socket, null);
        }
      }
      default -> throw new AssertionError("Unexpected Home Assistant command");
    }
  }

  private static void send(WebSocketChannel socket, Map<String, Object> data) {
    WebSockets.sendText(JSON.writeValueAsString(data), socket, null);
  }
}
