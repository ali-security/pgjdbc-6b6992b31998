/*
 * Copyright (c) 2026, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.gss;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.ietf.jgss.GSSContext;
import org.ietf.jgss.MessageProp;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

/**
 * Checks that GSS encrypted streams reject replayed, reordered and unencrypted tokens from the
 * backend, and that outgoing messages always request confidentiality.
 */
class GSSStreamsTest {
  private static final byte[] PAYLOAD = "SELECT 1".getBytes(StandardCharsets.UTF_8);

  /**
   * GSS context that "unwraps" and "wraps" by copying the bytes, and reports the token properties
   * in the {@link MessageProp} the way a GSS mechanism does.
   */
  private static final class FakeGssContext {
    final List<MessageProp> wrapProps = new ArrayList<>();
    final List<Boolean> wrapPrivacy = new ArrayList<>();
    Consumer<MessageProp> unwrapState = prop -> { };
    Consumer<MessageProp> wrapState = prop -> { };

    GSSContext proxy() {
      return (GSSContext) Proxy.newProxyInstance(GSSStreamsTest.class.getClassLoader(),
          new Class<?>[]{GSSContext.class}, (proxy, method, args) -> {
            String name = method.getName();
            if ("unwrap".equals(name) && args != null && args.length == 4
                && args[0] instanceof byte[]) {
              MessageProp prop = (MessageProp) args[3];
              // The mechanism writes the properties of each unwrapped token into the MessageProp
              prop.setPrivacy(true);
              prop.setSupplementaryStates(false, false, false, false, 0, null);
              unwrapState.accept(prop);
              return copy(args);
            }
            if ("wrap".equals(name) && args != null && args.length == 4
                && args[0] instanceof byte[]) {
              MessageProp prop = (MessageProp) args[3];
              wrapProps.add(prop);
              wrapPrivacy.add(prop.getPrivacy());
              wrapState.accept(prop);
              return copy(args);
            }
            if ("hashCode".equals(name)) {
              return System.identityHashCode(proxy);
            }
            if ("equals".equals(name)) {
              return proxy == args[0];
            }
            if ("toString".equals(name)) {
              return "FakeGssContext";
            }
            throw new UnsupportedOperationException(name);
          });
    }

    private static byte[] copy(Object[] args) {
      byte[] buf = (byte[]) args[0];
      int off = (Integer) args[1];
      int len = (Integer) args[2];
      return Arrays.copyOfRange(buf, off, off + len);
    }
  }

  private static byte[] frame(byte[] token) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(token.length >>> 24);
    out.write(token.length >>> 16);
    out.write(token.length >>> 8);
    out.write(token.length);
    out.write(token, 0, token.length);
    return out.toByteArray();
  }

  private static GSSInputStream inputStream(FakeGssContext context, MessageProp messageProp) {
    return new GSSInputStream(new ByteArrayInputStream(frame(PAYLOAD)), context.proxy(),
        messageProp);
  }

  private static void assertRejected(FakeGssContext context, String message) {
    GSSInputStream in = inputStream(context, new MessageProp(0, true));
    byte[] buf = new byte[PAYLOAD.length];
    IOException e = assertThrows(IOException.class, () -> in.read(buf, 0, buf.length));
    assertEquals(message, e.getMessage());
    assertNull(in.unencrypted, "rejected token must not be buffered");
    assertEquals(0, in.unencryptedLength, "rejected token must not be buffered");
    assertArrayEquals(new byte[PAYLOAD.length], buf, "rejected token must not be returned");
  }

  @Test
  void readAcceptsEncryptedTokenInSequence() throws IOException {
    FakeGssContext context = new FakeGssContext();
    GSSInputStream in = inputStream(context, new MessageProp(0, true));
    byte[] buf = new byte[PAYLOAD.length];
    assertEquals(PAYLOAD.length, in.read(buf, 0, buf.length));
    assertArrayEquals(PAYLOAD, buf);
  }

  @Test
  void readRejectsReplayedToken() {
    FakeGssContext context = new FakeGssContext();
    context.unwrapState = prop -> prop.setSupplementaryStates(true, false, false, false, 0, null);
    assertRejected(context, "Backend sent a GSS packet out of sequence.");
  }

  @Test
  void readRejectsOldToken() {
    FakeGssContext context = new FakeGssContext();
    context.unwrapState = prop -> prop.setSupplementaryStates(false, true, false, false, 0, null);
    assertRejected(context, "Backend sent a GSS packet out of sequence.");
  }

  @Test
  void readRejectsReorderedToken() {
    FakeGssContext context = new FakeGssContext();
    context.unwrapState = prop -> prop.setSupplementaryStates(false, false, true, false, 0, null);
    assertRejected(context, "Backend sent a GSS packet out of sequence.");
  }

  @Test
  void readRejectsTokenAfterGap() {
    FakeGssContext context = new FakeGssContext();
    context.unwrapState = prop -> prop.setSupplementaryStates(false, false, false, true, 0, null);
    assertRejected(context, "Backend sent a GSS packet out of sequence.");
  }

  @Test
  void readRejectsSignedOnlyToken() {
    FakeGssContext context = new FakeGssContext();
    context.unwrapState = prop -> prop.setPrivacy(false);
    assertRejected(context, "Backend sent a GSS packet that is not encrypted.");
  }

  @Test
  void writeKeepsConfidentialityAfterSignedOnlyTokenIsReceived() throws IOException {
    FakeGssContext context = new FakeGssContext();
    context.unwrapState = prop -> prop.setPrivacy(false);
    // PGStream shares one MessageProp between the input and the output stream
    MessageProp shared = new MessageProp(0, true);
    GSSInputStream in = new GSSInputStream(new ByteArrayInputStream(frame(PAYLOAD)),
        context.proxy(), shared);
    ByteArrayOutputStream sink = new ByteArrayOutputStream();
    GSSOutputStream out = new GSSOutputStream(sink, context.proxy(), shared, 64);

    byte[] buf = new byte[PAYLOAD.length];
    assertThrows(IOException.class, () -> in.read(buf, 0, buf.length));
    assertFalse(shared.getPrivacy(), "unwrap reports the token properties in the shared prop");

    out.write(PAYLOAD);
    out.flush();

    assertEquals(1, context.wrapProps.size());
    assertTrue(context.wrapPrivacy.get(0), "outgoing message must request confidentiality");
    assertEquals(0, context.wrapProps.get(0).getQOP());
    assertNotSame(shared, context.wrapProps.get(0), "wrap must not use the shared MessageProp");
    assertArrayEquals(frame(PAYLOAD), sink.toByteArray());
  }

  @Test
  void writeRequestsConfidentialityForEveryToken() throws IOException {
    FakeGssContext context = new FakeGssContext();
    MessageProp shared = new MessageProp(0, true);
    ByteArrayOutputStream sink = new ByteArrayOutputStream();
    GSSOutputStream out = new GSSOutputStream(sink, context.proxy(), shared, 64);

    out.write(PAYLOAD);
    out.flush();
    // Same as an unwrap of a signed-only token through the shared MessageProp
    shared.setPrivacy(false);
    out.write(PAYLOAD);
    out.flush();

    assertEquals(2, context.wrapProps.size());
    assertTrue(context.wrapPrivacy.get(0), "first outgoing message must request confidentiality");
    assertTrue(context.wrapPrivacy.get(1), "second outgoing message must request confidentiality");
  }

  @Test
  void writeFailsWhenMechanismWouldNotEncrypt() {
    FakeGssContext context = new FakeGssContext();
    context.wrapState = prop -> prop.setPrivacy(false);
    ByteArrayOutputStream sink = new ByteArrayOutputStream();
    GSSOutputStream out = new GSSOutputStream(sink, context.proxy(), new MessageProp(0, true), 64);

    IOException e = assertThrows(IOException.class, () -> {
      out.write(PAYLOAD);
      out.flush();
    });
    assertEquals("Outgoing GSS message would not use confidentiality.", e.getMessage());
    assertEquals(0, sink.size(), "unencrypted token must not be sent");
  }
}
