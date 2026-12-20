/*
 * Copyright (c) 2023, PostgreSQL Global Development Group
 * See the LICENSE file in the project root for more information.
 */

package org.postgresql.ssl;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.postgresql.PGProperty;
import org.postgresql.test.TestUtil;
import org.postgresql.util.PSQLException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

/**
 * SSL certificate and key files must be read with a bounded size, so that an endless or blocking
 * source (e.g. {@code sslrootcert=/dev/zero} or a named pipe) can't make the connection hang while
 * consuming CPU.
 */
class CertificateFileReaderTest {
  private static final Duration TIMEOUT = Duration.ofSeconds(30);
  private static final String DEV_ZERO = "/dev/zero";

  @TempDir
  File tempDir;

  @Test
  void readsRegularFile() throws IOException {
    byte[] data = "-----BEGIN CERTIFICATE-----\n".getBytes(StandardCharsets.US_ASCII);
    File file = writeFile("cert.crt", data);
    assertArrayEquals(data, CertificateFileReader.readFile(file.getPath()));
  }

  @Test
  void readsEmptyFile() throws IOException {
    File file = writeFile("empty.crt", new byte[0]);
    assertArrayEquals(new byte[0], CertificateFileReader.readFile(file.getPath()));
  }

  @Test
  void readsFileOfMaximumSize() throws IOException {
    byte[] data = new byte[16];
    Arrays.fill(data, (byte) 'x');
    File file = writeFile("max.crt", data);
    assertArrayEquals(data, CertificateFileReader.readFile(file, 16));
  }

  @Test
  void rejectsFileExceedingMaximumSize() throws IOException {
    File file = writeFile("big.crt", new byte[17]);
    IOException e = assertThrows(IOException.class,
        () -> CertificateFileReader.readFile(file, 16));
    assertFalse(e instanceof FileNotFoundException, "the file exists, so it must be a read error");
  }

  @Test
  void rejectsFileExceedingDefaultMaximumSize() throws IOException {
    File file = createFile("huge.crt", CertificateFileReader.MAX_FILE_SIZE + 1L);
    IOException e = assertThrows(IOException.class,
        () -> CertificateFileReader.readFile(file.getPath()));
    assertFalse(e instanceof FileNotFoundException, "the file exists, so it must be a read error");
  }

  @Test
  void rejectsMissingFile() {
    File file = new File(tempDir, "missing.crt");
    assertThrows(FileNotFoundException.class,
        () -> CertificateFileReader.readFile(file.getPath()));
  }

  @Test
  void rejectsDirectory() {
    assertThrows(FileNotFoundException.class,
        () -> CertificateFileReader.readFile(tempDir.getPath()));
  }

  @Test
  void rejectsEndlessDevice() {
    assumeDevZero();
    assertThrowsQuickly(FileNotFoundException.class,
        () -> CertificateFileReader.readFile(DEV_ZERO));
  }

  @Test
  void rejectsNamedPipe() throws Exception {
    File fifo = createNamedPipe();
    assertThrowsQuickly(FileNotFoundException.class,
        () -> CertificateFileReader.readFile(fifo.getPath()));
  }

  @Test
  void libPQFactoryRejectsEndlessRootCertificate() {
    assumeDevZero();
    Properties info = verifyCaProperties(DEV_ZERO);
    PSQLException e = assertThrowsQuickly(PSQLException.class, () -> new LibPQFactory(info));
    assertInstanceOf(FileNotFoundException.class, e.getCause());
  }

  @Test
  void libPQFactoryRejectsNamedPipeRootCertificate() throws Exception {
    File fifo = createNamedPipe();
    Properties info = verifyCaProperties(fifo.getPath());
    PSQLException e = assertThrowsQuickly(PSQLException.class, () -> new LibPQFactory(info));
    assertInstanceOf(FileNotFoundException.class, e.getCause());
  }

  @Test
  void libPQFactoryRejectsOversizedRootCertificate() throws IOException {
    File file = createFile("huge-root.crt", CertificateFileReader.MAX_FILE_SIZE + 1L);
    Properties info = verifyCaProperties(file.getPath());
    PSQLException e = assertThrowsQuickly(PSQLException.class, () -> new LibPQFactory(info));
    IOException cause = assertInstanceOf(IOException.class, e.getCause());
    assertFalse(cause instanceof FileNotFoundException,
        "the file exists, so it must be a read error");
  }

  @Test
  void libPQFactoryLoadsRootCertificate() throws Exception {
    Properties info = verifyCaProperties(TestUtil.getSslTestCertPath("goodroot.crt"));
    assertNotNull(new LibPQFactory(info).getDefaultCipherSuites());
  }

  @Test
  void lazyKeyManagerRejectsEndlessCertificate() {
    assumeDevZero();
    LazyKeyManager km = new LazyKeyManager(DEV_ZERO, null,
        new LibPQFactory.ConsoleCallbackHandler("sslpwd"), false);
    assertTimeoutPreemptively(TIMEOUT, () -> assertNull(km.getCertificateChain("user")));
    PSQLException e = assertThrows(PSQLException.class, km::throwKeyManagerException);
    assertInstanceOf(FileNotFoundException.class, e.getCause());
  }

  @Test
  void lazyKeyManagerIgnoresEndlessDefaultCertificate() throws Exception {
    assumeDevZero();
    LazyKeyManager km = new LazyKeyManager(DEV_ZERO, null,
        new LibPQFactory.ConsoleCallbackHandler("sslpwd"), true);
    assertTimeoutPreemptively(TIMEOUT, () -> assertNull(km.getCertificateChain("user")));
    // It is not an error if there is no usable file at the default location
    km.throwKeyManagerException();
  }

  @Test
  void lazyKeyManagerRejectsEndlessKey() {
    assumeDevZero();
    LazyKeyManager km = new LazyKeyManager(TestUtil.getSslTestCertPath("goodclient.crt"),
        DEV_ZERO, new LibPQFactory.ConsoleCallbackHandler("sslpwd"), false);
    assertTimeoutPreemptively(TIMEOUT, () -> assertNull(km.getPrivateKey("user")));
    PSQLException e = assertThrows(PSQLException.class, km::throwKeyManagerException);
    assertInstanceOf(FileNotFoundException.class, e.getCause());
  }

  @Test
  void pkcs12KeyManagerRejectsEndlessKeyStore() throws Exception {
    assumeDevZero();
    PKCS12KeyManager km = new PKCS12KeyManager(DEV_ZERO,
        new LibPQFactory.ConsoleCallbackHandler("sslpwd"));
    assertTimeoutPreemptively(TIMEOUT, () -> assertNull(km.getCertificateChain("user")));
    PSQLException e = assertThrows(PSQLException.class, km::throwKeyManagerException);
    assertInstanceOf(FileNotFoundException.class, e.getCause());
  }

  @Test
  void singleCertValidatingFactoryRejectsEndlessCertificate() {
    assumeDevZero();
    GeneralSecurityException e = assertThrowsQuickly(GeneralSecurityException.class,
        () -> new SingleCertValidatingFactory("file:" + DEV_ZERO));
    assertInstanceOf(FileNotFoundException.class, e.getCause());
  }

  @Test
  void singleCertValidatingFactoryLoadsCertificateFile() throws Exception {
    SingleCertValidatingFactory factory = new SingleCertValidatingFactory(
        "file:" + TestUtil.getSslTestCertPath("goodroot.crt"));
    assertNotNull(factory.getDefaultCipherSuites());
  }

  private static <T extends Throwable> T assertThrowsQuickly(Class<T> expectedType,
      Executable executable) {
    return assertTimeoutPreemptively(TIMEOUT, () -> {
      return assertThrows(expectedType, executable);
    }, "Reading a non-regular or endless file must fail fast instead of hanging");
  }

  private static void assumeDevZero() {
    assumeTrue(new File(DEV_ZERO).exists(), DEV_ZERO + " is not available");
  }

  private static Properties verifyCaProperties(String sslRootCert) {
    Properties info = new Properties();
    PGProperty.SSL_MODE.set(info, "verify-ca");
    PGProperty.SSL_ROOT_CERT.set(info, sslRootCert);
    // No client certificate
    PGProperty.SSL_CERT.set(info, "");
    PGProperty.SSL_KEY.set(info, "");
    return info;
  }

  private File writeFile(String name, byte[] data) throws IOException {
    File file = new File(tempDir, name);
    Files.write(file.toPath(), data);
    return file;
  }

  private File createFile(String name, long length) throws IOException {
    File file = new File(tempDir, name);
    try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
      raf.setLength(length);
    }
    return file;
  }

  private File createNamedPipe() throws Exception {
    File fifo = new File(tempDir, "fifo.crt");
    boolean created;
    try {
      Process process = new ProcessBuilder("mkfifo", fifo.getAbsolutePath())
          .inheritIO()
          .start();
      created = process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0;
    } catch (IOException e) {
      // mkfifo is not available, e.g. on Windows
      created = false;
    }
    assumeTrue(created && fifo.exists() && !fifo.isFile(), "mkfifo is not available");
    return fifo;
  }
}
