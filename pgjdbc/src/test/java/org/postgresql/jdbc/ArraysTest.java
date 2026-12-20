/*
 * Copyright (c) 2018, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.jdbc;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.postgresql.core.Oid;
import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLState;

import org.junit.Test;

import java.math.BigDecimal;
import java.sql.SQLFeatureNotSupportedException;

public class ArraysTest {

  @Test(expected = PSQLException.class)
  public void testNonArrayNotSupported() throws Exception {
    ArrayEncoding.getArrayEncoder("asdflkj");
  }

  @Test(expected = PSQLException.class)
  public void testNoByteArray() throws Exception {
    ArrayEncoding.getArrayEncoder(new byte[] {});
  }

  @Test(expected = SQLFeatureNotSupportedException.class)
  public void testBinaryNotSupported() throws Exception {
    final ArrayEncoding.ArrayEncoder<BigDecimal[]> support = ArrayEncoding.getArrayEncoder(new BigDecimal[] {});

    assertFalse(support.supportBinaryRepresentation(Oid.FLOAT8_ARRAY));

    support.toBinaryRepresentation(null, new BigDecimal[] { BigDecimal.valueOf(3) }, Oid.FLOAT8_ARRAY);
  }

  @Test
  public void testRectangularMultiDimensionalStringArray() throws Exception {
    ArrayDecoding.PgArrayList list = ArrayDecoding.buildArrayList("{{a,b},{c,d}}", ',');
    Object array = ArrayDecoding.readStringArray(1, 0, Oid.TEXT, list, null);
    assertArrayEquals(new String[][]{{"a", "b"}, {"c", "d"}}, (Object[]) array);
  }

  @Test
  public void testJaggedMultiDimensionalStringArrayRejected() throws Exception {
    // The first sub-array is long and the others are short: the lengths taken from the first
    // sub-array of each level must not size an allocation far larger than the value holds.
    StringBuilder sb = new StringBuilder("{{");
    for (int i = 0; i < 1000; i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(i);
    }
    sb.append('}');
    for (int i = 0; i < 1000; i++) {
      sb.append(",{1}");
    }
    sb.append('}');
    ArrayDecoding.PgArrayList list = ArrayDecoding.buildArrayList(sb.toString(), ',');
    try {
      ArrayDecoding.readStringArray(1, 0, Oid.TEXT, list, null);
      fail("A jagged multidimensional array must be rejected");
    } catch (PSQLException e) {
      assertTrue(PSQLState.DATA_ERROR.getState().equals(e.getSQLState()));
    }
  }
}
