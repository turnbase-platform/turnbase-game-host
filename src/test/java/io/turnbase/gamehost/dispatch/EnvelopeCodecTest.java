package io.turnbase.gamehost.dispatch;

import static org.assertj.core.api.Assertions.assertThat;

import io.turnbase.gamehost.dispatch.EnvelopeCodec.ParsedInvocation;
import io.turnbase.gamehost.runtime.GameCallFailedException;
import io.turnbase.grpc.gamehost.v1.GameFailure;
import io.turnbase.grpc.gamehost.v1.GameFailureKind;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Game code writes this text, so every input must end in a result or a failure, never a throw. */
class EnvelopeCodecTest {

  @Test
  void aCompleteEnvelopeIsDecoded() {
    ParsedInvocation parsed =
        EnvelopeCodec.decodeInvocation(
            ok(
                "{\\\"a\\\":1}",
                "{\"type\":\"BROADCAST\",\"payloadJson\":\"{}\"},"
                    + "{\"type\":\"SEND_TO_PLAYER\",\"playerId\":\"p\",\"payloadJson\":\"1\"},"
                    + "{\"type\":\"SEND_TO_TEAM\",\"teamId\":\"t\",\"payloadJson\":\"null\"},"
                    + "{\"type\":\"LOG\",\"text\":\"hi\"},"
                    + "{\"type\":\"GAME_OVER\",\"resultsPayloadJson\":\"{}\",\"outcome\":"
                    + "{\"draw\":false,\"teamResults\":[{\"teamId\":\"t\",\"placement\":1,"
                    + "\"stats\":{\"k\":\"v\"}}],\"playerResults\":[{\"playerId\":\"p\","
                    + "\"stats\":{}}]}}"));

    assertThat(parsed.ok()).isTrue();
    assertThat(parsed.stateJson()).isEqualTo("{\"a\":1}");
    assertThat(parsed.effects()).hasSize(5);
    assertThat(EnvelopeCodec.decodeEffectsArray(parsed.effectsRawJson()))
        .isEqualTo(parsed.effects());
  }

  @Test
  void aFailureReportedByTheGuestKeepsItsKindAndAShortMessage() {
    GameFailure failure =
        failureOf(
            "{\"status\":\"FAILED\",\"failureKind\":\"HANDLER_EXCEPTION\",\"message\":\""
                + "x".repeat(5_000)
                + "\"}");

    assertThat(failure.getKind()).isEqualTo(GameFailureKind.GAME_FAILURE_KIND_HANDLER_EXCEPTION);
    assertThat(failure.getMessage().length()).isLessThanOrEqualTo(510);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "null",
        "[]",
        "nonsense",
        "{}",
        "{\"status\":\"OK\"}",
        "{\"status\":1}",
        "{\"status\":\"OK\",\"stateJson\":\"{}\"}",
        "{\"status\":\"OK\",\"stateJson\":{},\"effects\":[]}",
        "{\"status\":\"OK\",\"stateJson\":\"\",\"effects\":[]}",
        "{\"status\":\"OK\",\"stateJson\":\"{\",\"effects\":[]}",
        "{\"status\":\"OK\",\"stateJson\":\"{} {}\",\"effects\":[]}",
        "{\"status\":\"OK\",\"stateJson\":\"{}\",\"effects\":{}}",
        "{\"status\":\"OK\",\"stateJson\":\"{}\",\"effects\":[null]}",
        "{\"status\":\"OK\",\"stateJson\":\"{}\",\"effects\":[{\"type\":\"ROOT\"}]}",
        "{\"status\":\"OK\",\"stateJson\":\"{}\",\"effects\":[{\"type\":\"BROADCAST\"}]}",
        "{\"status\":\"OK\",\"stateJson\":\"{}\",\"effects\":[{\"type\":\"BROADCAST\","
            + "\"payloadJson\":\"{} x\"}]}",
        "{\"status\":\"OK\",\"stateJson\":\"{}\",\"effects\":[{\"type\":\"GAME_OVER\","
            + "\"resultsPayloadJson\":\"{}\"}]}",
        "{\"status\":\"OK\",\"stateJson\":\"{}\",\"effects\":[]} trailing",
        "{\"status\":\"FAILED\",\"failureKind\":\"NO_SUCH_KIND\",\"message\":\"m\"}"
      })
  void anythingElseIsMalformedOutput(String envelope) {
    assertThat(failureOf(envelope).getKind())
        .isEqualTo(GameFailureKind.GAME_FAILURE_KIND_MALFORMED_OUTPUT);
    assertThat(EnvelopeCodec.decodeView(envelope).ok()).isFalse();
  }

  @Test
  void aStateOverTheLimitIsRefused() {
    assertThat(failureOf(ok("\\\"" + "x".repeat(10 * 1024 * 1024) + "\\\"", "")).getKind())
        .isEqualTo(GameFailureKind.GAME_FAILURE_KIND_STATE_TOO_LARGE);
  }

  @Test
  void aSmallPayloadThatWouldParseIntoMillionsOfObjectsIsRefused() {
    String bomb = "[" + "[],".repeat(1_000_000) + "0]";

    assertThat(
            failureOf(ok("{}", "{\"type\":\"BROADCAST\",\"payloadJson\":\"" + bomb + "\"}"))
                .getKind())
        .isEqualTo(GameFailureKind.GAME_FAILURE_KIND_MALFORMED_OUTPUT);
  }

  @Test
  void deepNestingIsRefusedInsteadOfOverflowingTheStack() {
    assertThat(failureOf(ok("[".repeat(100_000), "")).getKind())
        .isEqualTo(GameFailureKind.GAME_FAILURE_KIND_MALFORMED_OUTPUT);
    assertThat(failureOf("[".repeat(100_000)).getKind())
        .isEqualTo(GameFailureKind.GAME_FAILURE_KIND_MALFORMED_OUTPUT);
  }

  @Test
  void tooManyEffectsAreRefused() {
    String log = "{\"type\":\"LOG\",\"text\":\"a\"}";

    assertThat(EnvelopeCodec.decodeInvocation(ok("{}", (log + ",").repeat(999) + log)).ok())
        .isTrue();
    assertThat(EnvelopeCodec.decodeInvocation(ok("{}", (log + ",").repeat(1_000) + log)).ok())
        .isFalse();
  }

  @Test
  void aCallThatEndedWithoutAReplyIsAFailureOfItsKind() {
    GameCallFailedException timeout =
        new GameCallFailedException(GameFailureKind.GAME_FAILURE_KIND_TIMEOUT, "late");

    assertThat(
            Objects.requireNonNull(
                    EnvelopeCodec.invocation(
                            () -> {
                              throw timeout;
                            })
                        .failure())
                .getKind())
        .isEqualTo(GameFailureKind.GAME_FAILURE_KIND_TIMEOUT);
    assertThat(
            EnvelopeCodec.view(
                    () -> {
                      throw timeout;
                    })
                .ok())
        .isFalse();
  }

  private static String ok(String escapedState, String effects) {
    return "{\"status\":\"OK\",\"stateJson\":\""
        + escapedState
        + "\",\"effects\":["
        + effects
        + "]}";
  }

  private static GameFailure failureOf(String envelope) {
    ParsedInvocation parsed = EnvelopeCodec.decodeInvocation(envelope);
    assertThat(parsed.ok()).isFalse();
    return Objects.requireNonNull(parsed.failure());
  }
}
