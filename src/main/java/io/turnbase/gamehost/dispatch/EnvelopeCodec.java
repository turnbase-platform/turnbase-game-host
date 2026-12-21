package io.turnbase.gamehost.dispatch;

import com.google.protobuf.ByteString;
import io.turnbase.gamehost.runtime.GameCallFailedException;
import io.turnbase.grpc.gamehost.v1.BroadcastEffect;
import io.turnbase.grpc.gamehost.v1.Effect;
import io.turnbase.grpc.gamehost.v1.GameFailure;
import io.turnbase.grpc.gamehost.v1.GameFailureKind;
import io.turnbase.grpc.gamehost.v1.GameOutcome;
import io.turnbase.grpc.gamehost.v1.GameOverEffect;
import io.turnbase.grpc.gamehost.v1.LogEffect;
import io.turnbase.grpc.gamehost.v1.PlayerResult;
import io.turnbase.grpc.gamehost.v1.SendToPlayerEffect;
import io.turnbase.grpc.gamehost.v1.SendToTeamEffect;
import io.turnbase.grpc.gamehost.v1.TeamResult;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Decodes the InvocationEnvelope/ViewEnvelope JSON that crosses the guest boundary
 * (game-host-internals.md §3.3) into proto types, mirroring the encode schema in {@code
 * io.turnbase.gamehost.bridge.PlatformJson} from the host side of the boundary.
 *
 * <p>The text is written by the game and may be anything. Whatever is not a complete, well-formed
 * envelope within the limits below becomes {@code MALFORMED_OUTPUT}; no input makes these methods
 * throw a parsing error.
 */
final class EnvelopeCodec {

  /** The game-development-experience.md limits on state and payloads, enforced on this side too. */
  private static final int MAX_JSON_BYTES = 10 * 1024 * 1024;

  /**
   * Small JSON tokens cost far more memory once parsed than on the wire (10 MB of {@code [],} is
   * several hundred MB of objects), and the Platform parses every payload. Bounds that.
   */
  private static final long MAX_TOKENS = 500_000;

  private static final int MAX_EFFECTS = 1_000;

  private static final JsonMapper MAPPER =
      JsonMapper.builder(
              JsonFactory.builder()
                  .streamReadConstraints(
                      StreamReadConstraints.builder().maxTokenCount(MAX_TOKENS).build())
                  .build())
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  private EnvelopeCodec() {}

  record ParsedInvocation(
      boolean ok,
      String stateJson,
      List<Effect> effects,
      String effectsRawJson,
      @Nullable GameFailure failure) {}

  record ParsedView(boolean ok, String viewJson, @Nullable GameFailure failure) {}

  /**
   * Runs a call into the game and decodes its reply; a call that ended without one is a failure.
   * {@code CodeLoadFailedException} passes through: at creation it is a transport status (§12).
   */
  static ParsedInvocation invocation(Supplier<String> call) {
    try {
      return decodeInvocation(call.get());
    } catch (GameCallFailedException e) {
      return failed(failure(e.kind(), e.description()));
    }
  }

  /** Like {@link #invocation}, for {@code Resync}. */
  static ParsedView view(Supplier<String> call) {
    try {
      return decodeView(call.get());
    } catch (GameCallFailedException e) {
      return new ParsedView(false, "", failure(e.kind(), e.description()));
    }
  }

  static ParsedInvocation decodeInvocation(String envelopeJson) {
    try {
      return readInvocation(envelopeJson);
    } catch (RuntimeException e) {
      return failed(malformed(e));
    }
  }

  static ParsedView decodeView(String envelopeJson) {
    try {
      return readView(envelopeJson);
    } catch (RuntimeException e) {
      return new ParsedView(false, "", malformed(e));
    }
  }

  private static ParsedInvocation failed(GameFailure failure) {
    return new ParsedInvocation(false, "", List.of(), "[]", failure);
  }

  private static GameFailure malformed(RuntimeException e) {
    return failure(
        GameFailureKind.GAME_FAILURE_KIND_MALFORMED_OUTPUT, "malformed reply: " + e.getMessage());
  }

  private static ParsedInvocation readInvocation(String envelopeJson) {
    JsonNode node = readTree(envelopeJson);
    if ("OK".equals(text(node, "status"))) {
      String stateJson = text(node, "stateJson");
      if (tooLarge(stateJson)) {
        return failed(
            failure(GameFailureKind.GAME_FAILURE_KIND_STATE_TOO_LARGE, "state is over 10 MB"));
      }
      requireJson(stateJson);
      JsonNode effectsNode = node.get("effects");
      return new ParsedInvocation(
          true, stateJson, decodeEffects(effectsNode), effectsNode.toString(), null);
    }
    return failed(failure(text(node, "failureKind"), text(node, "message")));
  }

  private static ParsedView readView(String envelopeJson) {
    JsonNode node = readTree(envelopeJson);
    if ("OK".equals(text(node, "status"))) {
      return new ParsedView(true, payload(node, "viewJson"), null);
    }
    return new ParsedView(false, "", failure(text(node, "failureKind"), text(node, "message")));
  }

  static List<Effect> decodeEffectsArray(String effectsJsonArray) {
    return decodeEffects(readTree(effectsJsonArray));
  }

  static GameFailure failure(String kind, String message) {
    return failure(GameFailureKind.valueOf("GAME_FAILURE_KIND_" + kind), message);
  }

  private static GameFailure failure(GameFailureKind kind, String message) {
    return GameFailure.newBuilder()
        .setKind(kind)
        .setMessage(GameCallFailedException.shorten(message))
        .build();
  }

  private static List<Effect> decodeEffects(JsonNode effectsNode) {
    if (effectsNode == null || !effectsNode.isArray() || effectsNode.size() > MAX_EFFECTS) {
      throw new IllegalArgumentException("effects is not a list of at most " + MAX_EFFECTS);
    }
    List<Effect> effects = new ArrayList<>();
    for (JsonNode effectNode : effectsNode) {
      effects.add(decodeEffect(effectNode));
    }
    return List.copyOf(effects);
  }

  private static Effect decodeEffect(JsonNode node) {
    String type = text(node, "type");
    return switch (type) {
      case "BROADCAST" ->
          Effect.newBuilder()
              .setBroadcast(
                  BroadcastEffect.newBuilder()
                      .setPayload(ByteString.copyFromUtf8(payload(node, "payloadJson"))))
              .build();
      case "SEND_TO_PLAYER" ->
          Effect.newBuilder()
              .setSendToPlayer(
                  SendToPlayerEffect.newBuilder()
                      .setPlayerId(text(node, "playerId"))
                      .setPayload(ByteString.copyFromUtf8(payload(node, "payloadJson"))))
              .build();
      case "SEND_TO_TEAM" ->
          Effect.newBuilder()
              .setSendToTeam(
                  SendToTeamEffect.newBuilder()
                      .setTeamId(text(node, "teamId"))
                      .setPayload(ByteString.copyFromUtf8(payload(node, "payloadJson"))))
              .build();
      case "LOG" ->
          Effect.newBuilder().setLog(LogEffect.newBuilder().setEntry(text(node, "text"))).build();
      case "GAME_OVER" ->
          Effect.newBuilder()
              .setGameOver(
                  GameOverEffect.newBuilder()
                      .setOutcome(decodeOutcome(node.get("outcome")))
                      .setResultsPayload(
                          ByteString.copyFromUtf8(payload(node, "resultsPayloadJson"))))
              .build();
      default -> throw new IllegalArgumentException("unknown effect type");
    };
  }

  private static GameOutcome decodeOutcome(JsonNode node) {
    GameOutcome.Builder outcome = GameOutcome.newBuilder().setDraw(node.get("draw").asBoolean());
    for (JsonNode teamResult : node.get("teamResults")) {
      outcome.addTeamResults(
          TeamResult.newBuilder()
              .setTeamId(text(teamResult, "teamId"))
              .setPlacement(teamResult.get("placement").asInt())
              .putAllStats(stringMap(teamResult.get("stats")))
              .build());
    }
    for (JsonNode playerResult : node.get("playerResults")) {
      outcome.addPlayerResults(
          PlayerResult.newBuilder()
              .setPlayerId(text(playerResult, "playerId"))
              .putAllStats(stringMap(playerResult.get("stats")))
              .build());
    }
    return outcome.build();
  }

  private static Map<String, String> stringMap(JsonNode node) {
    Map<String, String> map = new LinkedHashMap<>();
    for (Map.Entry<String, JsonNode> entry : node.properties()) {
      map.put(entry.getKey(), entry.getValue().asString());
    }
    return map;
  }

  private static String text(JsonNode node, String field) {
    JsonNode value = node.get(field);
    if (value == null || !value.isString()) {
      throw new IllegalArgumentException(field + " is not a string");
    }
    return value.stringValue();
  }

  /** A field that itself holds JSON: the frontend and the Platform parse it, so it must be. */
  private static String payload(JsonNode node, String field) {
    String json = text(node, field);
    if (tooLarge(json)) {
      throw new IllegalArgumentException(field + " is over 10 MB");
    }
    requireJson(json);
    return json;
  }

  private static boolean tooLarge(String json) {
    return json.length() > MAX_JSON_BYTES
        || json.getBytes(StandardCharsets.UTF_8).length > MAX_JSON_BYTES;
  }

  /** Exactly one JSON value. Streams through it, so nothing is built in memory. */
  private static void requireJson(String json) {
    try (JsonParser parser = MAPPER.createParser(json)) {
      if (parser.nextToken() == null) {
        throw new IllegalArgumentException("empty JSON");
      }
      parser.skipChildren();
      if (parser.nextToken() != null) {
        throw new IllegalArgumentException("more than one JSON value");
      }
    }
  }

  private static JsonNode readTree(String json) {
    try {
      return MAPPER.readTree(json);
    } catch (JacksonException e) {
      throw new IllegalArgumentException("not a JSON envelope", e);
    }
  }
}
