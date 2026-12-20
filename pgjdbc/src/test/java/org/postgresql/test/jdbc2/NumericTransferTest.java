/*
 * Copyright (c) 2020, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.test.jdbc2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.postgresql.PGProperty;
import org.postgresql.core.Oid;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Properties;

@RunWith(Parameterized.class)
public class NumericTransferTest extends BaseTest4 {
  public NumericTransferTest(BinaryMode binaryMode) {
    setBinaryMode(binaryMode);
  }

  @Override
  protected void updateProperties(Properties props) {
    super.updateProperties(props);
    PGProperty.BINARY_TRANSFER_ENABLE.set(props, Oid.NUMERIC);
  }

  @Parameterized.Parameters(name = "binary = {0}")
  public static Iterable<Object[]> data() {
    Collection<Object[]> ids = new ArrayList<Object[]>();
    for (BinaryMode binaryMode : BinaryMode.values()) {
      ids.add(new Object[]{binaryMode});
    }
    return ids;
  }

  @Test
  public void receive100000() throws SQLException {
    Statement statement = con.createStatement();
    for (String sign : new String[]{"", "-"}) {
      for (int i = 0; i < 100; i++) {
        final String sql = "SELECT " + sign + "1E+" + i + "::numeric";
        ResultSet rs = statement.executeQuery(sql);
        rs.next();
        if (i == 0) {
          final String expected = sign + "1";
          assertEquals("getString for " + sql, expected, rs.getString(1));
          assertEquals("getBigDecimal for " + sql, expected, rs.getBigDecimal(1).toString());
        } else {
          final String expected = sign + String.format("1%0" + i + "d", 0);
          assertEquals("getString for " + sql, expected, rs.getString(1));
          assertEquals("getBigDecimal for " + sql, expected, rs.getBigDecimal(1).toString());
        }
        rs.close();
      }
    }
    statement.close();
  }

  @Test
  public void sendReceive100000() throws SQLException {
    PreparedStatement statement = con.prepareStatement("select ?::numeric");
    for (String sign : new String[]{"", "-"}) {
      for (int i = 0; i < 100; i++) {
        final String expected = sign + (i == 0 ? 1 : String.format("1%0" + i + "d", 0));
        statement.setBigDecimal(1, new BigDecimal(expected));
        ResultSet rs = statement.executeQuery();
        rs.next();
        assertEquals("getString for " + expected, expected, rs.getString(1));
        assertEquals("getBigDecimal for " + expected, expected, rs.getBigDecimal(1).toString());
        rs.close();
      }
    }
    statement.close();
  }

  /**
   * A scale of 65536 does not fit the binary dscale and used to reach the server as 0, which
   * turned 1E-65536 into 0.
   */
  @Test
  public void sendScaleBeyondBinaryRange() throws SQLException {
    assertSentValueIsNotAltered(new BigDecimal(BigInteger.ONE, 65536));
  }

  /**
   * A weight of 32768 does not fit the binary int2 and used to reach the server as -32768, which
   * turned 1E+131072 into 0.
   */
  @Test
  public void sendWeightBeyondBinaryRange() throws SQLException {
    assertSentValueIsNotAltered(new BigDecimal(BigInteger.ONE, -131072));
  }

  @Test
  public void sendLargestBinaryScale() throws SQLException {
    // Simple mode inlines the value as 1E-16383, and older servers reject exponents beyond 1000
    assumeNotSimpleQueryMode();
    final BigDecimal expected = new BigDecimal(BigInteger.ONE, 16383);
    PreparedStatement statement = con.prepareStatement("select ?::numeric");
    statement.setBigDecimal(1, expected);
    ResultSet rs = statement.executeQuery();
    rs.next();
    assertEquals(expected, rs.getBigDecimal(1));
    rs.close();
    statement.close();
  }

  /**
   * The server may reject a value the binary format cannot hold, but it must never receive a
   * different number.
   */
  private void assertSentValueIsNotAltered(BigDecimal value) throws SQLException {
    PreparedStatement statement = con.prepareStatement("select ?::numeric");
    try {
      statement.setBigDecimal(1, value);
      final ResultSet rs;
      try {
        rs = statement.executeQuery();
      } catch (SQLException e) {
        // The server reported the out-of-range value instead of storing another number
        return;
      }
      rs.next();
      final BigDecimal actual = rs.getBigDecimal(1);
      rs.close();
      assertTrue("server received " + actual + " instead of " + value,
          actual != null && value.compareTo(actual) == 0);
    } finally {
      statement.close();
    }
  }
}
