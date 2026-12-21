package io.turnbase.gamehost.bridge;

import static org.assertj.core.api.Assertions.assertThat;

import io.turnbase.gamehost.bridge.fixture.CountState;
import io.turnbase.gamehost.bridge.fixture.CountingGame;
import io.turnbase.gamehost.sandbox.TestJars;
import io.turnbase.gamehost.wire.SandboxWire;
import io.turnbase.gamehost.wire.SandboxWire.Op;
import io.turnbase.gamehost.wire.SandboxWire.Reply;
import io.turnbase.gamehost.wire.SandboxWire.Status;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Objects;
import org.junit.jupiter.api.Test;

class SandboxMainTest {

  private static final String GAME = CountingGame.class.getName();
  private static final String PLAYER =
      "{\"playerId\":\"00000000-0000-0000-0000-000000000001\",\"displayName\":\"A\","
          + "\"teamId\":\"00000000-0000-0000-0000-000000000002\"}";

  private final ByteArrayOutputStream requests = new ByteArrayOutputStream();
  private int id;

  @Test
  void aWholeRoomIsPlayedOverThePipe() throws IOException {
    send(Op.LOAD, TestJars.of(CountingGame.class, CountState.class));
    send(Op.CREATE_SESSION, "s", GAME, "[]", "{\"start\":2}");
    send(Op.ACTION, "s", "{\"count\":2}", PLAYER, "{\"by\":3}");
    send(Op.PLAYER_LEFT, "s", "{\"count\":5}", PLAYER, "LEFT");
    send(Op.RESYNC, "s", "{\"count\":5}", "null", "SPECTATOR");

    DataInputStream replies = serve();

    assertThat(reply(replies, 1)).isEqualTo(new Reply(Status.OK, ""));
    assertThat(reply(replies, 2).text()).contains("{\\\"count\\\":2}");
    assertThat(reply(replies, 3).text()).contains("{\\\"count\\\":5}", "SEND_TO_PLAYER");
    assertThat(reply(replies, 4).text()).contains("\"OK\"");
    assertThat(reply(replies, 5).text()).contains("viewJson");
  }

  @Test
  void aRestoredRoomContinuesWithoutInit() throws IOException {
    send(Op.LOAD, TestJars.of(CountingGame.class, CountState.class));
    send(Op.RESTORE_SESSION, "s", GAME);
    send(Op.ACTION, "s", "{\"count\":5}", PLAYER, "{\"by\":1}");

    DataInputStream replies = serve();

    reply(replies, 1);
    assertThat(reply(replies, 2)).isEqualTo(new Reply(Status.OK, ""));
    assertThat(reply(replies, 3).text()).contains("{\\\"count\\\":6}");
  }

  @Test
  void aMissingEntryClassIsACodeLoadErrorAndTheProcessKeepsServing() throws IOException {
    send(Op.LOAD, TestJars.of(CountingGame.class, CountState.class));
    send(Op.CREATE_SESSION, "s", "no.such.Game", "[]", "{}");
    send(Op.ACTION, "unknown-session", "{}", PLAYER, "{}");

    DataInputStream replies = serve();

    reply(replies, 1);
    assertThat(reply(replies, 2).status()).isEqualTo(Status.CODE_LOAD_ERROR);
    assertThat(reply(replies, 3).status()).isEqualTo(Status.UNEXPECTED_ERROR);
  }

  @Test
  void theLoaderServesClassesAndResourcesFromTheJarOnly() throws Exception {
    InMemoryGameLoader loader =
        new InMemoryGameLoader(TestJars.of(CountState.class), ClassLoader.getPlatformClassLoader());

    URL url = Objects.requireNonNull(loader.getResource("data.txt"));
    try (var in = url.openStream()) {
      assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("from the jar");
    }
    assertThat(Collections.list(loader.getResources("data.txt"))).hasSize(1);
    assertThat(loader.getResource("missing.txt")).isNull();
    assertThat(Collections.list(loader.getResources("missing.txt"))).isEmpty();
  }

  private void send(Op op, String... arguments) throws IOException {
    byte[][] bytes = new byte[arguments.length][];
    for (int i = 0; i < bytes.length; i++) {
      bytes[i] = arguments[i].getBytes(StandardCharsets.UTF_8);
    }
    send(op, bytes);
  }

  private void send(Op op, byte[]... arguments) throws IOException {
    SandboxWire.writeRequest(new DataOutputStream(requests), ++id, op, arguments);
  }

  private DataInputStream serve() throws IOException {
    ByteArrayOutputStream replies = new ByteArrayOutputStream();
    SandboxMain.serve(new ByteArrayInputStream(requests.toByteArray()), replies);
    return new DataInputStream(new ByteArrayInputStream(replies.toByteArray()));
  }

  private static Reply reply(DataInputStream replies, int id) throws IOException {
    return SandboxWire.readReply(replies, id, SandboxWire.MAX_REPLY_BYTES);
  }
}
