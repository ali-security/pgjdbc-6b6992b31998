/*
 * Copyright (c) 2020, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

import java.math.BigDecimal;
import java.math.BigInteger;

/**
 * Tests unusual binary representations of numeric values.
 * @author Brett Okken
 */
public class UnusualBigDecimalByteConverterTest {

  /**
   * Typically a number < 1 would have sections of leading '0' values represented in weight
   * rather than including as short values.
   */
  @Test
  public void test_4_leading_0() {
    //len 2
    //weight -1
    //scale 5
    final byte[] data = new byte[] {0, 2, -1, -1, 0, 0, 0, 5, 0, 0, 23, 112};
    final BigDecimal actual = (BigDecimal) ByteConverter.numeric(data);
    assertEquals(new BigDecimal("0.00006"), actual);
  }

  /**
   * The binary dscale holds 14 bits. A scale of 65536 used to be written as 0, so the server
   * received 0 instead of 1E-65536.
   */
  @Test
  public void scaleAboveBinaryRangeIsRejected() {
    assertThrows(IllegalArgumentException.class,
        () -> ByteConverter.numeric(new BigDecimal(BigInteger.ONE, 65536)));
    assertThrows(IllegalArgumentException.class,
        () -> ByteConverter.numeric(new BigDecimal(BigInteger.ONE, 16384)));
    assertThrows(IllegalArgumentException.class,
        () -> ByteConverter.numeric(new BigDecimal("999999.99e-262144")));
    assertThrows(IllegalArgumentException.class,
        () -> ByteConverter.numeric(new BigDecimal(BigInteger.ZERO, 65536)));
  }

  /**
   * A huge scale must be rejected before the matching power of ten is computed.
   */
  @Test(timeout = 10000)
  public void hugeScaleIsRejectedQuickly() {
    assertThrows(IllegalArgumentException.class,
        () -> ByteConverter.numeric(new BigDecimal("1e-200000000")));
  }

  /**
   * The binary weight is an int2. A weight of 32768 used to be written as -32768, so the server
   * received 1E-131072 instead of 1E+131072.
   */
  @Test
  public void weightAboveShortIsRejected() {
    assertThrows(IllegalArgumentException.class,
        () -> ByteConverter.numeric(new BigDecimal(BigInteger.ONE, -131072)));
  }

  /**
   * A scale of {@link Integer#MIN_VALUE} gives a weight far below {@link Short#MIN_VALUE}, whose
   * low 16 bits used to be sent as 0, so the server received 1 instead of 1E+2147483648.
   */
  @Test
  public void weightBelowShortIsRejected() {
    assertThrows(IllegalArgumentException.class,
        () -> ByteConverter.numeric(new BigDecimal(BigInteger.ONE, Integer.MIN_VALUE)));
  }

  @Test
  public void largestBinaryScaleAndWeightRoundTrip() {
    BigDecimalByteConverterTest.testBinary(new BigDecimal(BigInteger.ONE, 16383));
    BigDecimalByteConverterTest.testBinary(new BigDecimal(BigInteger.ONE, -131068));
  }
}
