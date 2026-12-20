/*
 * Copyright (c) 2024, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.core.v3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.postgresql.PGProperty;
import org.postgresql.test.TestUtil;
import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLState;

import org.junit.jupiter.api.Test;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Startup parameters are sent to the server as NUL-terminated key/value pairs. A NUL inside a
 * value (user, database, options, currentSchema, ApplicationName, replication) would end that
 * value early and turn the rest of it into further parameters, and since the server keeps the last
 * assignment of a name, an injected parameter overrides what the driver sent before it (for
 * instance the {@code user} or {@code database}). The driver must refuse such values before
 * anything is written to the server.
 */
class StartupParameterInjectionTest {

  private static final int TIMEOUT_MS = 10_000;

  // ---------------------------------------------------------------------------
  // Fake server: proves that nothing reaches the wire
  // ---------------------------------------------------------------------------

  @Test
  void nulInUserIsRejected() throws Exception {
    Properties props = fakeServerProperties();
    PGProperty.USER.set(props, "test\0database\0postgres");
    assertRejectedBeforeStartupPacket("test", props, "user");
  }

  @Test
  void nulInDatabaseFromUrlIsRejected() throws Exception {
    // URL decoding turns %00 into a NUL character in the database name
    assertRejectedBeforeStartupPacket("test%00user%00postgres", fakeServerProperties(),
        "database");
  }

  @Test
  void nulInOptionsIsRejected() throws Exception {
    Properties props = fakeServerProperties();
    PGProperty.OPTIONS.set(props, "-c statement_timeout=0\0user\0postgres");
    assertRejectedBeforeStartupPacket("test", props, "options");
  }

  @Test
  void nulInCurrentSchemaIsRejected() throws Exception {
    Properties props = fakeServerProperties();
    PGProperty.CURRENT_SCHEMA.set(props, "public\0user\0postgres");
    assertRejectedBeforeStartupPacket("test", props, "search_path");
  }

  @Test
  void nulInApplicationNameIsRejected() throws Exception {
    Properties props = fakeServerProperties();
    // application_name is only part of the startup packet when the server is assumed to be 9.0+
    PGProperty.ASSUME_MIN_SERVER_VERSION.set(props, "9.0");
    PGProperty.APPLICATION_NAME.set(props, "app\0user\0postgres");
    assertRejectedBeforeStartupPacket("test", props, "application_name");
  }

  @Test
  void nulInReplicationIsRejected() throws Exception {
    Properties props = fakeServerProperties();
    // replication is only part of the startup packet when the server is assumed to be 9.4+
    PGProperty.ASSUME_MIN_SERVER_VERSION.set(props, "9.4");
    PGProperty.REPLICATION.set(props, "database\0user\0postgres");
    assertRejectedBeforeStartupPacket("test", props, "replication");
  }

  /**
   * Control for the tests above: with clean values the startup packet does reach the fake server,
   * so the absence of a packet in the rejection tests is meaningful.
   */
  @Test
  void cleanValuesAreSentInStartupPacket() throws Exception {
    Properties props = fakeServerProperties();
    PGProperty.ASSUME_MIN_SERVER_VERSION.set(props, "9.0");
    PGProperty.APPLICATION_NAME.set(props, "clean-app");
    try (FakeServer server = new FakeServer()) {
      // The fake server hangs up right after reading the startup packet, so the attempt fails
      assertThrows(SQLException.class, () -> connect(server, "test", props));
      Optional<byte[]> packet = server.awaitStartupPacket();
      assertTrue(packet.isPresent(), "the startup packet should have reached the server");
      String body = describe(packet.get());
      assertTrue(body.contains("user\\0test\\0"), "unexpected startup packet: " + body);
      assertTrue(body.contains("database\\0test\\0"), "unexpected startup packet: " + body);
      assertTrue(body.contains("application_name\\0clean-app\\0"),
          "unexpected startup packet: " + body);
    }
  }

  // ---------------------------------------------------------------------------
  // Real server
  // ---------------------------------------------------------------------------

  @Test
  void nulInApplicationNameIsRejectedByRealConnection() {
    Properties props = new Properties();
    PGProperty.ASSUME_MIN_SERVER_VERSION.set(props, "9.0");
    PGProperty.APPLICATION_NAME.set(props, "app\0search_path\0pg_catalog_injected");
    assertRejected(assertThrows(PSQLException.class, () -> openRealConnection(props)),
        "application_name");
  }

  @Test
  void nulInOptionsIsRejectedByRealConnection() {
    Properties props = new Properties();
    PGProperty.OPTIONS.set(props, "-c statement_timeout=0\0search_path\0pg_catalog_injected");
    assertRejected(assertThrows(PSQLException.class, () -> openRealConnection(props)),
        "options");
  }

  @Test
  void nulInCurrentSchemaIsRejectedByRealConnection() {
    Properties props = new Properties();
    PGProperty.CURRENT_SCHEMA.set(props, "public\0application_name\0injected");
    assertRejected(assertThrows(PSQLException.class, () -> openRealConnection(props)),
        "search_path");
  }

  @Test
  void cleanApplicationNameIsSentInStartupPacket() throws SQLException {
    Properties props = new Properties();
    PGProperty.ASSUME_MIN_SERVER_VERSION.set(props, "9.0");
    PGProperty.APPLICATION_NAME.set(props, "pgjdbc startup parameter test");
    try (Connection con = openRealConnection(props);
         Statement stmt = con.createStatement();
         ResultSet rs = stmt.executeQuery("SHOW application_name")) {
      assertTrue(rs.next());
      assertEquals("pgjdbc startup parameter test", rs.getString(1));
    }
  }

  // ---------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------

  private static Properties fakeServerProperties() {
    Properties props = new Properties();
    PGProperty.USER.set(props, "test");
    PGProperty.PASSWORD.set(props, "test");
    // Keep the exchange down to the startup packet: no SSL or GSS negotiation first
    PGProperty.SSL_MODE.set(props, "disable");
    PGProperty.GSS_ENC_MODE.set(props, "disable");
    PGProperty.CONNECT_TIMEOUT.set(props, TIMEOUT_MS / 1000);
    PGProperty.SOCKET_TIMEOUT.set(props, TIMEOUT_MS / 1000);
    return props;
  }

  private static void assertRejectedBeforeStartupPacket(String database, Properties props,
      String key) throws Exception {
    try (FakeServer server = new FakeServer()) {
      PSQLException ex = assertThrows(PSQLException.class,
          () -> connect(server, database, props));
      assertRejected(ex, key);
      Optional<byte[]> packet = server.awaitStartupPacket();
      assertFalse(packet.isPresent(),
          () -> "no startup packet may be sent for a value containing NUL, but the server got: "
              + describe(packet.get()));
    }
  }

  private static void assertRejected(PSQLException ex, String key) {
    assertEquals(PSQLState.INVALID_PARAMETER_VALUE.getState(), ex.getSQLState(),
        () -> "unexpected SQLState for " + ex);
    String message = ex.getMessage();
    assertNotNull(message);
    assertTrue(message.contains(key), "the message should name the parameter " + key + ": "
        + message);
  }

  private static void connect(FakeServer server, String database, Properties props)
      throws SQLException {
    TestUtil.initDriver();
    String url = "jdbc:postgresql://127.0.0.1:" + server.getPort() + "/" + database;
    try (Connection ignored = DriverManager.getConnection(url, props)) {
      // the fake server never completes a connection
    }
  }

  /**
   * Opens a connection to the test server. {@link TestUtil#getURL()} adds
   * {@code ApplicationName=Driver Tests} and URL parameters take precedence over the
   * {@link Properties}, so the URL used here carries no parameters: every setting comes from
   * {@code props}.
   */
  private static Connection openRealConnection(Properties props) throws SQLException {
    TestUtil.initDriver();
    PGProperty.USER.set(props, TestUtil.getUser());
    String password = TestUtil.getPassword();
    PGProperty.PASSWORD.set(props, password != null ? password : "");
    String sslPassword = TestUtil.getSslPassword();
    if (sslPassword != null) {
      PGProperty.SSL_PASSWORD.set(props, sslPassword);
    }
    String ssl = TestUtil.getSSL();
    if (ssl != null) {
      PGProperty.SSL.set(props, ssl);
    }
    PGProperty.GSS_ENC_MODE.set(props, TestUtil.getGSSEncMode().value);
    String url = "jdbc:postgresql://" + TestUtil.getServer() + ":" + TestUtil.getPort() + "/"
        + TestUtil.getDatabase();
    return DriverManager.getConnection(url, props);
  }

  private static String describe(byte[] packet) {
    return new String(packet, StandardCharsets.UTF_8).replace("\0", "\\0");
  }

  /**
   * Accepts a single connection and records the startup packet, if the client sends one. It hangs
   * up right after reading the packet.
   */
  private static final class FakeServer implements AutoCloseable {
    private final ServerSocket serverSocket;
    private final CompletableFuture<Optional<byte[]>> startupPacket = new CompletableFuture<>();

    FakeServer() throws IOException {
      serverSocket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
      serverSocket.setSoTimeout(TIMEOUT_MS);
      Thread thread = new Thread(this::serve, "fake-startup-packet-server");
      thread.setDaemon(true);
      thread.start();
    }

    int getPort() {
      return serverSocket.getLocalPort();
    }

    private void serve() {
      try (Socket socket = serverSocket.accept()) {
        socket.setSoTimeout(TIMEOUT_MS);
        DataInputStream in = new DataInputStream(socket.getInputStream());
        int length;
        try {
          length = in.readInt();
        } catch (EOFException e) {
          // the client hung up without sending anything
          startupPacket.complete(Optional.empty());
          return;
        }
        byte[] body = new byte[length - 4];
        in.readFully(body);
        startupPacket.complete(Optional.of(body));
      } catch (Throwable t) {
        startupPacket.completeExceptionally(t);
      }
    }

    Optional<byte[]> awaitStartupPacket() throws Exception {
      return startupPacket.get(2L * TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() throws IOException {
      serverSocket.close();
    }
  }
}
