package org.zalava.modules.homeassistant;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.zalava.api.InvocationContext;
import org.zalava.api.ProviderCapabilities;
import org.zalava.api.ProviderDescriptor;
import org.zalava.api.ZalavaOperationResult;
import org.zalava.api.ZalavaProvider;
import org.zalava.api.ZalavaToolDescriptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Agent-facing provider exposing bounded Home Assistant discovery and actions. */
final class HomeAssistantProvider implements ZalavaProvider {
  private static final String STATUS = "home_assistant_status";
  private static final String VERSION = "home_assistant_version";
  private static final String ENTITIES = "home_assistant_entities";
  private static final String MANAGED_SERVICE = "home_assistant_managed_service";
  private static final String ACTIONS = "home_assistant_actions";
  private static final String EXECUTE = "home_assistant_execute_action";
  private static final int MAX_ENTITIES = 500;

  private final HomeAssistantClient client;
  private final String instanceScope;

  HomeAssistantProvider(HomeAssistantClient client, String instanceScope) {
    this.client = client;
    this.instanceScope = instanceScope;
  }

  @Override
  public ProviderDescriptor descriptor() {
    return new ProviderDescriptor(
        "home-assistant",
        HomeAssistantZalavaModule.MODULE_ID,
        "home-automation",
        "Home Assistant",
        "Bounded Home Assistant discovery, validated actions and managed-service declaration",
        HomeAssistantZalavaModule.version(),
        ProviderCapabilities.toolsOnly(),
        List.of("home", "home-automation"),
        Map.of("instance", instanceScope));
  }

  @Override
  public ProviderCapabilities capabilities() {
    return descriptor().capabilities();
  }

  @Override
  public List<ZalavaToolDescriptor> listTools() {
    return List.of(
        tool(STATUS, "Reports whether the managed Home Assistant API is reachable."),
        tool(VERSION, "Returns the running Home Assistant version."),
        new ZalavaToolDescriptor(
            ENTITIES,
            "Lists live Home Assistant entity IDs, states and friendly names. Filter by domain, exact entity name or ID, and optionally one area or device. Ask which entity to use when multiple candidates match.",
            false,
            List.of("home"),
            Map.of(
                "type",
                "object",
                "properties",
                Map.of(
                    "domain", Map.of("type", "string", "pattern", "^[a-z0-9_]{1,128}$"),
                    "query", exactFilter("Exact entity ID or friendly name, ignoring case."),
                    "area", exactFilter("Exact area registry ID or name, ignoring case."),
                    "device", exactFilter("Exact device registry ID or name, ignoring case.")))),
        tool(
            MANAGED_SERVICE,
            "Returns the digest-pinned managed-service declaration for administrator approval."),
        tool(
            ACTIONS,
            "Discovers available actions and parameter metadata. Discovery does not prove target support."),
        new ZalavaToolDescriptor(
            EXECUTE,
            "Executes a currently discovered Home Assistant action. Requires host authorization and approval; success does not verify a physical outcome. Never retry an uncertain result without observing state.",
            true,
            List.of("home"),
            Map.of(
                "type",
                "object",
                "additionalProperties",
                false,
                "required",
                List.of("domain", "action", "entityId"),
                "properties",
                Map.of(
                    "domain", Map.of("type", "string", "pattern", "^[a-z0-9_]{1,128}$"),
                    "action", Map.of("type", "string", "pattern", "^[a-z0-9_]{1,128}$"),
                    "entityId",
                        Map.of(
                            "type",
                            "string",
                            "description",
                            "One explicit live entity ID in the action domain."),
                    "serviceData",
                        Map.of(
                            "type",
                            "object",
                            "description",
                            "Parameters described by discovery; no target overrides."),
                    "returnResponse",
                        Map.of(
                            "type",
                            "boolean",
                            "description",
                            "Set only when HA action requires or supports response data.")))));
  }

  @Override
  public ZalavaOperationResult callTool(
      String toolName, Map<String, Object> argumentValues, InvocationContext context) {
    JsonNode arguments = new JsonMapper().valueToTree(argumentValues);
    try {
      return switch (toolName) {
        case STATUS -> status();
        case VERSION -> ZalavaOperationResult.success(Map.of("version", client.version()));
        case ENTITIES -> entities(arguments);
        case MANAGED_SERVICE -> managedService();
        case ACTIONS -> {
          var actions = new HomeAssistantActions(client).discover();
          yield ZalavaOperationResult.success(Map.of("count", actions.size(), "actions", actions));
        }
        case EXECUTE -> {
          var accepted = new HomeAssistantActions(client).execute(arguments);
          yield new ZalavaOperationResult(
              true, accepted.content(), Map.of("zalava.executionEvidence", accepted.evidence()));
        }
        default -> ZalavaOperationResult.failure(Map.of("error", "Unknown tool: " + toolName));
      };
    } catch (HomeAssistantException exception) {
      return ZalavaOperationResult.failure(Map.of("error", exception.getMessage()));
    }
  }

  private ZalavaOperationResult status() {
    HomeAssistantClient.Response response = client.get("/api/");
    return ZalavaOperationResult.success(
        Map.of("statusCode", response.statusCode(), "reachable", response.ok()));
  }

  private ZalavaOperationResult entities(JsonNode arguments) {
    JsonNode domain = arguments.path("domain");
    if (!domain.isMissingNode()
        && (!domain.isString() || !domain.asString().matches("[a-z0-9_]{1,128}"))) {
      throw new HomeAssistantException("Invalid entity domain filter");
    }
    String query = readFilter(arguments, "query", "Entity query");
    String area = readFilter(arguments, "area", "Area filter");
    String device = readFilter(arguments, "device", "Device filter");
    if (!area.isEmpty() && !device.isEmpty()) {
      throw new HomeAssistantException("Choose one area or device filter");
    }
    Predicate<String> inScope = id -> true;
    if (!area.isEmpty() || !device.isEmpty()) {
      Set<String> membership =
          area.isEmpty()
              ? client.targetEntities(HomeAssistantTargets.Scope.DEVICE, device)
              : client.targetEntities(HomeAssistantTargets.Scope.AREA, area);
      inScope = membership::contains;
    }
    List<Map<String, Object>> entities =
        client.entities(MAX_ENTITIES, domain.asString(""), query, inScope);
    return ZalavaOperationResult.success(Map.of("count", entities.size(), "entities", entities));
  }

  private static Map<String, Object> exactFilter(String description) {
    return Map.of("type", "string", "maxLength", 257, "description", description);
  }

  private static String readFilter(JsonNode arguments, String key, String label) {
    JsonNode value = arguments.path(key);
    if (value.isMissingNode()) {
      return "";
    }
    if (!value.isString() || value.asString().length() > 257 || value.asString().isBlank()) {
      throw new HomeAssistantException(
          label + " must be a nonblank string of at most 257 characters");
    }
    return value.asString().strip();
  }

  private ZalavaOperationResult managedService() {
    var desired = HomeAssistantManagedService.desiredState();
    Map<String, Object> declaration = new LinkedHashMap<>();
    declaration.put("configured", true);
    declaration.put("resourceId", desired.resourceId());
    declaration.put("artifactReference", desired.artifactReference());
    declaration.put("revision", desired.revision());
    declaration.put("lifecycle", desired.lifecycle().name());
    declaration.put("ports", List.copyOf(desired.ports()));
    declaration.put("dataPaths", List.copyOf(desired.dataPaths()));
    declaration.put("secretReferences", List.copyOf(desired.secretReferences()));
    declaration.put("devices", List.copyOf(desired.devices()));
    declaration.put("administratorApprovalRequired", true);
    return ZalavaOperationResult.success(Map.copyOf(declaration));
  }

  private static ZalavaToolDescriptor tool(String name, String description) {
    return new ZalavaToolDescriptor(
        name, description, false, List.of("home"), Map.of("type", "object"));
  }
}
