/*
 * Copyright (c) 2024, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.core.v3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.postgresql.PGProperty;
import org.postgresql.test.TestUtil;
import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLState;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Base64;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * A server, or anyone on the network path when the server is not verified, could answer every
 * SCRAM exchange with a new AuthenticationSASL request. Each new exchange makes the driver derive
 * the salted password again (up to {@code scramMaxIterations} PBKDF2 rounds), and the
 * authentication loop has no limit, so a single connection attempt could be made to derive the
 * password any number of times. The driver must refuse a second AuthenticationSASL request, as
 * libpq does.
 */
class DuplicateSaslRequestTest {

  private static final int TIMEOUT_MS = 10_000;

  /** How many AuthenticationSASL requests the malicious server sends at most. */
  private static final int MAX_SASL_REQUESTS = 5;

  private static final int AUTH_REQ_SASL = 10;
  private static final int AUTH_REQ_SASL_CONTINUE = 11;

  /**
   * The server restarts SASL right after the client's SASLInitialResponse.
   */
  @Test
  void duplicateSaslRequestAfterInitialResponseIsRejected() throws Exception {
    try (MaliciousSaslServer server = new MaliciousSaslServer(false)) {
      PSQLException ex = assertThrows(PSQLException.class, () -> connect(server));
      assertDuplicateSaslRejected(ex);
      Transcript transcript = server.awaitTranscript();
      assertEquals(1, transcript.initialResponses,
          "the driver must not start a second SASL exchange on the same connection");
    }
  }

  /**
   * The attack as described: the server answers each SASLResponse (client-final-message, which
   * costs the client a full salted password derivation) with a new AuthenticationSASL request.
   */
  @Test
  void duplicateSaslRequestAfterClientFinalMessageIsRejected() throws Exception {
    try (MaliciousSaslServer server = new MaliciousSaslServer(true)) {
      PSQLException ex = assertThrows(PSQLException.class, () -> connect(server));
      assertDuplicateSaslRejected(ex);
      Transcript transcript = server.awaitTranscript();
      assertEquals(1, transcript.initialResponses,
          "the driver must not start a second SASL exchange on the same connection");
      assertEquals(1, transcript.finalResponses,
          "the salted password must be derived only once per connection attempt");
    }
  }

  // ---------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------

  private static void assertDuplicateSaslRejected(PSQLException ex) {
    assertEquals(PSQLState.PROTOCOL_VIOLATION.getState(), ex.getSQLState(),
        () -> "unexpected SQLState for " + ex);
    String message = ex.getMessage();
    assertNotNull(message);
    assertTrue(message.contains("duplicate SASL authentication request"),
        "unexpected message: " + message);
  }

  private static void connect(MaliciousSaslServer server) throws SQLException {
    TestUtil.initDriver();
    Properties props = new Properties();
    PGProperty.USER.set(props, "test");
    PGProperty.PASSWORD.set(props, "test");
    // Keep the exchange down to the startup packet and authentication: no SSL or GSS negotiation
    PGProperty.SSL_MODE.set(props, "disable");
    PGProperty.GSS_ENC_MODE.set(props, "disable");
    PGProperty.CONNECT_TIMEOUT.set(props, TIMEOUT_MS / 1000);
    PGProperty.SOCKET_TIMEOUT.set(props, TIMEOUT_MS / 1000);
    // TestUtil.getURL() adds parameters that would override the properties, so use a bare URL
    String url = "jdbc:postgresql://127.0.0.1:" + server.getPort() + "/test";
    try (Connection ignored = DriverManager.getConnection(url, props)) {
      // the malicious server never completes authentication
    }
  }

  private static final class Transcript {
    final int initialResponses;
    final int finalResponses;

    Transcript(int initialResponses, int finalResponses) {
      this.initialResponses = initialResponses;
      this.finalResponses = finalResponses;
    }
  }

  /**
   * Accepts a single connection, reads the startup packet and then keeps sending AuthenticationSASL
   * requests for as long as the client goes along with them (up to {@link #MAX_SASL_REQUESTS}).
   * It records how many SASL exchanges the client started and how many client-final-messages it
   * produced.
   */
  private static final class MaliciousSaslServer implements AutoCloseable {
    private final ServerSocket serverSocket;
    private final boolean completeScramRound;
    private final CompletableFuture<Transcript> transcript = new CompletableFuture<>();

    MaliciousSaslServer(boolean completeScramRound) throws IOException {
      this.completeScramRound = completeScramRound;
      serverSocket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
      serverSocket.setSoTimeout(TIMEOUT_MS);
      Thread thread = new Thread(this::serve, "fake-duplicate-sasl-server");
      thread.setDaemon(true);
      thread.start();
    }

    int getPort() {
      return serverSocket.getLocalPort();
    }

    private void serve() {
      int initialResponses = 0;
      int finalResponses = 0;
      try (Socket socket = serverSocket.accept()) {
        socket.setSoTimeout(TIMEOUT_MS);
        DataInputStream in = new DataInputStream(socket.getInputStream());
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());

        byte[] startupPacket = new byte[in.readInt() - 4];
        in.readFully(startupPacket);

        for (int i = 0; i < MAX_SASL_REQUESTS; i++) {
          sendAuthenticationSasl(out);
          Optional<byte[]> initialResponse = readPasswordMessage(in);
          if (!initialResponse.isPresent()) {
            break; // the client hung up instead of starting another exchange
          }
          initialResponses++;
          if (completeScramRound) {
            sendAuthenticationSaslContinue(out, clientNonce(initialResponse.get()));
            if (!readPasswordMessage(in).isPresent()) {
              break;
            }
            finalResponses++;
          }
        }
        transcript.complete(new Transcript(initialResponses, finalResponses));
      } catch (Throwable t) {
        transcript.completeExceptionally(t);
      }
    }

    private static void sendAuthenticationSasl(DataOutputStream out) throws IOException {
      // Advertised mechanism list, terminated by an empty entry
      byte[] mechanisms = "SCRAM-SHA-256\0\0".getBytes(StandardCharsets.UTF_8);
      out.writeByte('R');
      out.writeInt(4 + 4 + mechanisms.length);
      out.writeInt(AUTH_REQ_SASL);
      out.write(mechanisms);
      out.flush();
    }

    private static void sendAuthenticationSaslContinue(DataOutputStream out, String clientNonce)
        throws IOException {
      // A well formed server-first-message, so that the client goes on to derive the salted
      // password and to send its client-final-message
      String salt = Base64.getEncoder().encodeToString(
          "0123456789abcdef".getBytes(StandardCharsets.UTF_8));
      byte[] serverFirstMessage = ("r=" + clientNonce + "fakeServerNonce,s=" + salt + ",i=4096")
          .getBytes(StandardCharsets.UTF_8);
      out.writeByte('R');
      out.writeInt(4 + 4 + serverFirstMessage.length);
      out.writeInt(AUTH_REQ_SASL_CONTINUE);
      out.write(serverFirstMessage);
      out.flush();
    }

    /**
     * Reads a SASLInitialResponse or SASLResponse message and returns its body, or an empty value
     * if the client closed the connection instead.
     */
    private static Optional<byte[]> readPasswordMessage(DataInputStream in) throws IOException {
      int type;
      try {
        type = in.read();
      } catch (SocketException e) {
        // connection reset: the client hung up without reading everything we sent
        return Optional.empty();
      }
      if (type == -1) {
        return Optional.empty();
      }
      if (type != 'p') {
        throw new IOException("Expected a SASL response message, got " + (char) type);
      }
      int length;
      try {
        length = in.readInt();
      } catch (EOFException e) {
        return Optional.empty();
      }
      byte[] body = new byte[length - 4];
      in.readFully(body);
      return Optional.of(body);
    }

    /**
     * Extracts the client nonce out of the client-first-message of a SASLInitialResponse body.
     */
    private static String clientNonce(byte[] initialResponse) throws IOException {
      DataInputStream body = new DataInputStream(new ByteArrayInputStream(initialResponse));
      StringBuilder mechanism = new StringBuilder();
      for (int b = body.readUnsignedByte(); b != 0; b = body.readUnsignedByte()) {
        mechanism.append((char) b);
      }
      if (!"SCRAM-SHA-256".equals(mechanism.toString())) {
        throw new IOException("Unexpected SASL mechanism " + mechanism);
      }
      byte[] clientFirstMessage = new byte[body.readInt()];
      body.readFully(clientFirstMessage);
      String clientFirst = new String(clientFirstMessage, StandardCharsets.UTF_8);
      int nonceAt = clientFirst.indexOf(",r=");
      if (nonceAt < 0) {
        throw new IOException("No client nonce in " + clientFirst);
      }
      return clientFirst.substring(nonceAt + 3);
    }

    Transcript awaitTranscript() throws Exception {
      return transcript.get(2L * TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() throws IOException {
      serverSocket.close();
    }
  }
}
