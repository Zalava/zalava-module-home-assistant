package org.zalava.modules.homeassistant;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Resolves one registry entry and reads its current membership using fixed HA commands. */
final class HomeAssistantTargets implements WebSocket.Listener {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final int LIST_ID = 1;
  private static final int EXTRACT_ID = 2;

  enum Scope {
    AREA("area", "area_id", "config/area_registry/list"),
    DEVICE("device", "id", "config/device_registry/list");

    private final String label;
    private final String idField;
    private final String listCommand;

    Scope(String label, String idField, String listCommand) {
      this.label = label;
      this.idField = idField;
      this.listCommand = listCommand;
    }
  }

  private final Scope scope;
  private final String query;
  private final String token;
  private final int maximumBytes;
  private final CompletableFuture<Set<String>> result = new CompletableFuture<>();
  private final StringBuilder text = new StringBuilder();
  private String expectedType = "auth_required";
  private int expectedId;

  HomeAssistantTargets(Scope scope, String query, String token, int maximumBytes) {
    this.scope = scope;
    this.query = query;
    this.token = token;
    this.maximumBytes = maximumBytes;
  }

  Set<String> read(HttpClient http, URI endpoint, Duration timeout) {
    var opening = http.newWebSocketBuilder().connectTimeout(timeout).buildAsync(endpoint, this);
    opening.whenComplete(
        (socket, error) -> {
          if (error != null) {
            result.completeExceptionally(
                new HomeAssistantException("Home Assistant target discovery could not connect"));
          }
        });
    try {
      return result.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
    } catch (ExecutionException exception) {
      if (exception.getCause() instanceof HomeAssistantException failure) {
        throw failure;
      }
      throw new HomeAssistantException("Home Assistant target discovery failed");
    } catch (TimeoutException exception) {
      throw new HomeAssistantException("Home Assistant target discovery exceeded its deadline");
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      throw new HomeAssistantException("Home Assistant target discovery was interrupted");
    } finally {
      result.cancel(false);
      opening.thenAccept(WebSocket::abort);
      opening.cancel(true);
    }
  }

  @Override
  public void onOpen(WebSocket socket) {
    if (result.isDone()) {
      socket.abort();
    } else {
      socket.request(1);
    }
  }

  @Override
  public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
    try {
      require(
          data.length() <= maximumBytes - text.length(),
          "Home Assistant target discovery exceeds the bounded limit");
      text.append(data);
      if (last) {
        byte[] bytes = text.toString().getBytes(StandardCharsets.UTF_8);
        text.setLength(0);
        require(
            bytes.length <= maximumBytes,
            "Home Assistant target discovery exceeds the bounded limit");
        handleMessage(socket, JSON.readTree(bytes));
      }
      if (!result.isDone()) {
        socket.request(1);
      }
    } catch (JacksonException exception) {
      result.completeExceptionally(
          new HomeAssistantException("Invalid Home Assistant target discovery JSON"));
    } catch (HomeAssistantException exception) {
      result.completeExceptionally(exception);
    }
    return null;
  }

  @Override
  public CompletionStage<?> onBinary(WebSocket socket, ByteBuffer data, boolean last) {
    result.completeExceptionally(
        new HomeAssistantException("Invalid Home Assistant target discovery message"));
    return null;
  }

  @Override
  public CompletionStage<?> onClose(WebSocket socket, int code, String reason) {
    result.completeExceptionally(
        new HomeAssistantException("Home Assistant target discovery connection closed"));
    return null;
  }

  @Override
  public void onError(WebSocket socket, Throwable error) {
    result.completeExceptionally(
        new HomeAssistantException("Home Assistant target discovery connection failed"));
  }

  private void handleMessage(WebSocket socket, JsonNode message) {
    require(
        message != null && message.isObject(), "Invalid Home Assistant target discovery message");
    String type = message.path("type").asString("");
    require(!"auth_invalid".equals(type), "Home Assistant target discovery authentication failed");
    require(expectedType.equals(type), "Unexpected Home Assistant target discovery message");
    switch (type) {
      case "auth_required" -> {
        expectedType = "auth_ok";
        send(socket, Map.of("type", "auth", "access_token", token));
      }
      case "auth_ok" -> {
        expectedType = "result";
        expectedId = LIST_ID;
        send(socket, Map.of("id", LIST_ID, "type", scope.listCommand));
      }
      default -> {
        JsonNode id = message.path("id");
        require(
            id.isIntegralNumber() && id.asInt() == expectedId,
            "Unexpected Home Assistant target discovery result ID");
        require(
            message.path("success").isBoolean() && message.path("success").asBoolean(),
            "Home Assistant target discovery command failed");
        JsonNode payload = message.path("result");
        if (expectedId == LIST_ID) {
          String targetId = matchingId(payload);
          expectedId = EXTRACT_ID;
          send(
              socket,
              Map.of(
                  "id",
                  EXTRACT_ID,
                  "type",
                  "extract_from_target",
                  "target",
                  Map.of(scope.label + "_id", List.of(targetId)),
                  "primary_entities_only",
                  false));
        } else {
          result.complete(entityIds(payload.path("referenced_entities")));
        }
      }
    }
  }

  private String matchingId(JsonNode entries) {
    require(entries.isArray(), "Invalid Home Assistant " + scope.label + " registry");
    String normalizedQuery = HomeAssistantNameMatcher.normalize(query);
    Set<String> exactMatches = new LinkedHashSet<>();
    Set<String> aliasMatches = new LinkedHashSet<>();
    Set<String> tokenMatches = new LinkedHashSet<>();
    Set<String> available = new LinkedHashSet<>();
    for (JsonNode entry : entries) {
      String id = entry.path(scope.idField).asString("");
      if (!id.matches("[a-z0-9_]{1,128}")) {
        continue;
      }
      if (id.equalsIgnoreCase(query)
          || (!normalizedQuery.isEmpty()
              && HomeAssistantNameMatcher.normalize(id).equals(normalizedQuery))) {
        return id;
      }
      String primaryName = primaryName(entry);
      if (available.size() < 20) {
        available.add(primaryName.isBlank() ? id : primaryName);
      }
      List<String> aliases = secondaryNames(entry, primaryName);
      if (HomeAssistantNameMatcher.exactNormalizedMatch(primaryName, query)) {
        exactMatches.add(id);
      } else if (aliases.stream()
          .anyMatch(alias -> HomeAssistantNameMatcher.exactNormalizedMatch(alias, query))) {
        aliasMatches.add(id);
      } else if (HomeAssistantNameMatcher.matchesTokens(primaryName, query)
          || HomeAssistantNameMatcher.matchesTokens(id, query)
          || aliases.stream()
              .anyMatch(alias -> HomeAssistantNameMatcher.matchesTokens(alias, query))) {
        tokenMatches.add(id);
      }
    }
    Set<String> winner =
        !exactMatches.isEmpty()
            ? exactMatches
            : !aliasMatches.isEmpty() ? aliasMatches : tokenMatches;
    require(!winner.isEmpty(), noMatchMessage(available));
    require(
        winner.size() == 1,
        "Several Home Assistant "
            + scope.label
            + " entries share that name. Search by entity name or use a registry ID.");
    return winner.iterator().next();
  }

  private String primaryName(JsonNode entry) {
    String name = entry.path("name").asString("").strip();
    if (scope == Scope.DEVICE) {
      String custom = entry.path("name_by_user").asString("").strip();
      if (!custom.isBlank()) {
        return custom;
      }
    }
    return name;
  }

  private List<String> secondaryNames(JsonNode entry, String primaryName) {
    List<String> names = new ArrayList<>();
    if (scope == Scope.DEVICE) {
      String original = entry.path("name").asString("").strip();
      if (!original.isBlank() && !original.equals(primaryName)) {
        names.add(original);
      }
    }
    JsonNode aliases = entry.path("aliases");
    if (aliases.isArray()) {
      for (JsonNode alias : aliases) {
        if (alias.isString() && !alias.asString().isBlank()) {
          names.add(alias.asString().strip());
        }
      }
    }
    return names;
  }

  private String noMatchMessage(Set<String> available) {
    if (available.isEmpty()) {
      return "No Home Assistant "
          + scope.label
          + " matched. Search by entity name or use a registry ID.";
    }
    return "No Home Assistant "
        + scope.label
        + " matched. Available "
        + scope.label
        + "s: "
        + String.join(", ", available)
        + ".";
  }

  private static Set<String> entityIds(JsonNode entities) {
    require(entities.isArray(), "Invalid Home Assistant target membership");
    Set<String> ids = new HashSet<>();
    for (JsonNode entity : entities) {
      require(entity.isString(), "Invalid Home Assistant target entity ID");
      ids.add(entity.asString());
    }
    return Set.copyOf(ids);
  }

  private void send(WebSocket socket, Map<String, Object> command) {
    socket
        .sendText(JSON.writeValueAsString(command), true)
        .exceptionally(
            error -> {
              result.completeExceptionally(
                  new HomeAssistantException("Home Assistant target discovery request failed"));
              return null;
            });
  }

  private static void require(boolean valid, String message) {
    if (!valid) {
      throw new HomeAssistantException(message);
    }
  }
}
