/*
 * Copyright (c) 2020, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.LongAdder;

/**
 *
 * @author Brett Okken
 */
public class AsciiStringInternerTest {

  @Test
  public void testCanonicalValue() throws Exception {
    AsciiStringInterner interner = new AsciiStringInterner();
    String s1 = "testCanonicalValue";
    byte[] bytes = s1.getBytes(StandardCharsets.US_ASCII);
    String interned = interner.getString(bytes, 0, bytes.length, null);

    //interned value should be equal
    assertEquals(s1, interned);
    //but should be different instance
    assertNotSame(s1, interned);
    //asking for it again, however should return same instance
    assertSame(interned, interner.getString(bytes, 0, bytes.length, null));

    //now show that we can get the value back from a different byte[]
    byte[] bytes2 = new byte[128];
    System.arraycopy(bytes, 0, bytes2, 73, bytes.length);
    assertSame(interned, interner.getString(bytes2, 73, bytes.length, null));

    //now we will mutate the original byte[] to show that does not affect the map
    Arrays.fill(bytes, (byte) 13);
    assertSame(interned, interner.getString(bytes2, 73, bytes.length, null));
  }

  @Test
  public void testStagedValue() throws Exception {
    AsciiStringInterner interner = new AsciiStringInterner();
    String s1 = "testStagedValue";
    interner.putString(s1);
    byte[] bytes = s1.getBytes(StandardCharsets.US_ASCII);
    String interned = interner.getString(bytes, 0, bytes.length, null);
    // should be same instance
    assertSame(s1, interned);
    //asking for it again should also return same instance
    assertSame(s1, interner.getString(bytes, 0, bytes.length, null));

    //now show that we can get the value back from a different byte[]
    byte[] bytes2 = new byte[128];
    System.arraycopy(bytes, 0, bytes2, 73, bytes.length);
    assertSame(s1, interner.getString(bytes2, 73, bytes.length, null));
  }

  @Test
  public void testNonAsciiValue() throws Exception {
    final Encoding encoding = Encoding.getJVMEncoding("UTF-8");
    AsciiStringInterner interner = new AsciiStringInterner();
    String s1 = "testNonAsciiValue" + '\u03C0'; // add multi-byte to string to make invalid for intern
    byte[] bytes = s1.getBytes(StandardCharsets.UTF_8);
    String interned = interner.getString(bytes, 0, bytes.length, encoding);

    //interned value should be equal
    assertEquals(s1, interned);
    //but should be different instance
    assertNotSame(s1, interned);
    //asking for it again should again return a different instance
    final String interned2 = interner.getString(bytes, 0, bytes.length, encoding);
    assertEquals(s1, interned2);
    assertNotSame(s1, interned2);
    assertNotSame(interned, interned2);
  }

  @Test
  public void testToString() throws Exception {
    AsciiStringInterner interner = new AsciiStringInterner();
    assertEquals("empty", "AsciiStringInterner []", interner.toString());
    interner.putString("s1");
    assertEquals("empty", "AsciiStringInterner ['s1']", interner.toString());
    interner.getString("s2".getBytes(StandardCharsets.US_ASCII), 0, 2, null);
    assertEquals("empty", "AsciiStringInterner ['s1', 's2']", interner.toString());
  }

  @Test
  public void testGarbageCleaning() throws Exception {
    final byte[] bytes = new byte[100000];
    for (int i = 0; i < 100000; ++i) {
      bytes[i] = (byte) ThreadLocalRandom.current().nextInt(128);
    }
    final AsciiStringInterner interner = new AsciiStringInterner();
    final LongAdder length = new LongAdder();
    final Callable<Void> c = () -> {
      for (int i = 0; i < 25000; ++i) {
        String str;
        try {
          str = interner.getString(bytes, 0, ThreadLocalRandom.current().nextInt(1000, bytes.length), null);
        } catch (IOException e) {
          throw new IllegalStateException(e);
        }
        length.add(str.length());
      }
      return null;
    };
    final ExecutorService exec = Executors.newCachedThreadPool();
    try {
      exec.invokeAll(Arrays.asList(c, c, c, c));
    } finally {
      exec.shutdown();
    }
    //this is really just done to make sure java cannot tell that nothing is really being done
    assertTrue(length.sum() > 0);
  }

  /**
   * Labels come from the server, so many of them can share a hash. Each one must still resolve to
   * its own canonical instance, whatever the offset of the bytes it is looked up with.
   */
  @Test
  public void testCollidingHashes() throws Exception {
    final String[] values = collidingValues(10);
    final AsciiStringInterner interner = new AsciiStringInterner();
    final String[] interned = new String[values.length];
    for (int i = 0; i < values.length; ++i) {
      final byte[] bytes = values[i].getBytes(StandardCharsets.US_ASCII);
      interned[i] = interner.getString(bytes, 0, bytes.length, null);
      assertEquals(values[i], interned[i]);
    }
    assertEquals("all values stored", values.length, interner.cache.size());

    final byte[] buffer = new byte[64];
    for (int i = 0; i < values.length; ++i) {
      final byte[] bytes = values[i].getBytes(StandardCharsets.US_ASCII);
      Arrays.fill(buffer, (byte) 'x');
      System.arraycopy(bytes, 0, buffer, 17, bytes.length);
      assertSame(values[i], interned[i], interner.getString(buffer, 17, bytes.length, null));
      assertSame(values[i], interned[i],
          interner.getStringIfPresent(buffer, 17, bytes.length, null));
    }
    assertEquals("no extra values stored", values.length, interner.cache.size());
  }

  /**
   * Values staged with {@link AsciiStringInterner#putString(String)} that share a hash must be
   * found again, and a colliding value that was never stored must not be mistaken for one of them.
   */
  @Test
  public void testCollidingHashesStagedValues() throws Exception {
    final String[] values = collidingValues(9);
    final AsciiStringInterner interner = new AsciiStringInterner();
    // stage every other value
    for (int i = 0; i < values.length; i += 2) {
      assertTrue(values[i], interner.putString(values[i]));
    }
    final byte[] buffer = new byte[64];
    for (int i = 0; i < values.length; ++i) {
      final byte[] bytes = values[i].getBytes(StandardCharsets.US_ASCII);
      System.arraycopy(bytes, 0, buffer, 5, bytes.length);
      final String present = interner.getStringIfPresent(buffer, 5, bytes.length, null);
      assertEquals(values[i], present);
      if (i % 2 == 0) {
        assertSame(values[i], values[i], present);
        assertSame(values[i], values[i], interner.getString(buffer, 5, bytes.length, null));
      } else {
        assertNotSame(values[i], values[i], present);
        assertNotSame(values[i], present,
            interner.getStringIfPresent(buffer, 5, bytes.length, null));
      }
    }
    assertEquals("only staged values stored", (values.length + 1) / 2, interner.cache.size());
  }

  /**
   * {@link java.util.concurrent.ConcurrentHashMap} keeps a bin of keys with equal hashes ordered,
   * and so searches it in logarithmic time, only when the runtime class of the key implements
   * {@code Comparable} of its own type. Otherwise many server labels with one hash make every
   * lookup scan the whole bin.
   */
  @Test
  public void testCacheKeyIsComparableToItself() throws Exception {
    final Class<?> keyClass = cacheKeyClass();
    assertTrue("cache key class must be final so every key has the same runtime class",
        Modifier.isFinal(keyClass.getModifiers()));
    boolean comparableToItself = false;
    for (Type type : keyClass.getGenericInterfaces()) {
      if (type instanceof ParameterizedType) {
        final ParameterizedType parameterized = (ParameterizedType) type;
        final Type[] arguments = parameterized.getActualTypeArguments();
        if (parameterized.getRawType() == Comparable.class
            && arguments.length == 1 && arguments[0] == keyClass) {
          comparableToItself = true;
        }
      }
    }
    assertTrue(keyClass.getName() + " must implement Comparable<" + keyClass.getSimpleName() + ">",
        comparableToItself);
  }

  /**
   * The order of cache keys must agree with their equality, or an ordered bin of keys that share
   * a hash would lose entries.
   */
  @Test
  public void testCacheKeyOrderConsistentWithEquals() throws Exception {
    final String[] values = collidingValues(6);
    final List<Object> keys = new ArrayList<>();
    for (int i = 0; i < values.length; ++i) {
      final byte[] bytes = values[i].getBytes(StandardCharsets.US_ASCII);
      final byte[] padded = new byte[bytes.length + 2 * i + 1];
      System.arraycopy(bytes, 0, padded, i, bytes.length);
      final Object stored = newCacheKey(bytes, 0, bytes.length);
      final Object lookup = newCacheKey(padded, i, bytes.length);
      assertEquals(values[i], stored, lookup);
      assertEquals(values[i], stored.hashCode(), lookup.hashCode());
      assertEquals(values[i], 0, compare(stored, lookup));
      assertEquals(values[i], 0, compare(lookup, stored));
      keys.add(i % 2 == 0 ? stored : lookup);
    }
    for (int i = 0; i < keys.size(); ++i) {
      for (int j = 0; j < keys.size(); ++j) {
        final Object a = keys.get(i);
        final Object b = keys.get(j);
        assertEquals(values[i] + " / " + values[j], i == j, a.equals(b));
        assertEquals(values[i] + " / " + values[j], a.hashCode(), b.hashCode());
        assertEquals(values[i] + " / " + values[j],
            Integer.signum(values[i].compareTo(values[j])), Integer.signum(compare(a, b)));
      }
    }
    // a shorter key sorts first
    final byte[] shorter = "Aa".getBytes(StandardCharsets.US_ASCII);
    final byte[] longer = "AaBB".getBytes(StandardCharsets.US_ASCII);
    assertTrue(compare(newCacheKey(shorter, 0, 2), newCacheKey(longer, 0, 4)) < 0);
    assertTrue(compare(newCacheKey(longer, 0, 4), newCacheKey(shorter, 0, 2)) > 0);
  }

  /**
   * Builds {@code 2^blocks} distinct ascii values of the same length that all share one hash, by
   * joining {@code "Aa"} and {@code "BB"}, which have the same hash.
   */
  private static String[] collidingValues(int blocks) {
    final String[] values = new String[1 << blocks];
    for (int i = 0; i < values.length; ++i) {
      final StringBuilder sb = new StringBuilder(2 * blocks);
      for (int b = blocks - 1; b >= 0; --b) {
        sb.append((i & (1 << b)) == 0 ? "Aa" : "BB");
      }
      values[i] = sb.toString();
    }
    for (String value : values) {
      assertEquals(value, values[0].hashCode(), value.hashCode());
    }
    return values;
  }

  private static Class<?> cacheKeyClass() throws Exception {
    final Field cache = AsciiStringInterner.class.getDeclaredField("cache");
    final Type keyType = ((ParameterizedType) cache.getGenericType()).getActualTypeArguments()[0];
    return (Class<?>) keyType;
  }

  private static Object newCacheKey(byte[] bytes, int offset, int length) throws Exception {
    int hash = 1;
    for (int i = offset; i < offset + length; ++i) {
      hash = 31 * hash + bytes[i];
    }
    final Constructor<?> constructor = cacheKeyClass()
        .getDeclaredConstructor(int.class, byte[].class, int.class, int.class);
    constructor.setAccessible(true);
    return constructor.newInstance(hash, bytes, offset, length);
  }

  private static int compare(Object a, Object b) throws Exception {
    final Method compareTo = cacheKeyClass().getDeclaredMethod("compareTo", cacheKeyClass());
    compareTo.setAccessible(true);
    return (Integer) compareTo.invoke(a, b);
  }
}
