package io.turnbase.gamehost.wire;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import io.turnbase.gamehost.wire.SandboxWire.MalformedReplyException;
import io.turnbase.gamehost.wire.SandboxWire.Op;
import io.turnbase.gamehost.wire.SandboxWire.Reply;
import io.turnbase.gamehost.wire.SandboxWire.Request;
import io.turnbase.gamehost.wire.SandboxWire.Status;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SandboxWireTest {

  @Test
  void aRequestSurvivesTheRoundTrip() throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    SandboxWire.writeRequest(
        new DataOutputStream(bytes), 7, Op.RESTORE_SESSION, utf8("söme"), utf8(""));

    Request request = SandboxWire.readRequest(input(bytes));

    assertThat(request.id()).isEqualTo(7);
    assertThat(request.op()).isEqualTo(Op.RESTORE_SESSION);
    assertThat(request.text(0)).isEqualTo("söme");
    assertThat(request.text(1)).isEmpty();
  }

  @Test
  void aRequestWithTheWrongNumberOfArgumentsIsNotWritten() {
    assertThatIllegalArgumentException()
        .isThrownBy(
            () ->
                SandboxWire.writeRequest(
                    new DataOutputStream(new ByteArrayOutputStream()), 1, Op.LOAD));
  }

  @Test
  void aReplySurvivesTheRoundTrip() throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    SandboxWire.writeReply(new DataOutputStream(bytes), 3, Status.UNEXPECTED_ERROR, "ż");

    assertThat(SandboxWire.readReply(input(bytes), 3, 100))
        .isEqualTo(new Reply(Status.UNEXPECTED_ERROR, "ż"));
  }

  @ParameterizedTest
  @CsvSource({
    "4, 0, 0", // answers another request
    "3, 3, 0", // unknown status
    "3, 255, 0",
    "3, 0, -1",
    "3, 0, 101",
    "3, 0, 2147483647"
  })
  void aReplyWithAnyFieldOutOfRangeIsMalformed(int id, int status, int length) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    DataOutputStream out = new DataOutputStream(bytes);
    out.writeInt(id);
    out.writeByte(status);
    out.writeInt(length);

    assertThatExceptionOfType(MalformedReplyException.class)
        .isThrownBy(() -> SandboxWire.readReply(input(bytes), 3, 100));
  }

  @Test
  void aReplyShorterThanItClaimsIsTheEndOfThePipe() throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    DataOutputStream out = new DataOutputStream(bytes);
    out.writeInt(3);
    out.writeByte(0);
    out.writeInt(50);
    out.writeInt(0);

    assertThatExceptionOfType(EOFException.class)
        .isThrownBy(() -> SandboxWire.readReply(input(bytes), 3, 100));
  }

  private static byte[] utf8(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  private static DataInputStream input(ByteArrayOutputStream bytes) {
    return new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
  }
}
