package io.github.awesomedog.soma.infra.sqlite;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

import io.github.awesomedog.soma.support.Hashing;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

public final class SqliteSupport {

  private static final Logger LOG = LoggerFactory.getLogger(SqliteSupport.class);
  private static final DateTimeFormatter BACKUP_STAMP =
      DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
  private static final Pattern MISSING_SCHEMA_OBJECT =
      Pattern.compile("no such (table|column|index|view|trigger):", Pattern.CASE_INSENSITIVE);

  private SqliteSupport() {}

  public static void backupDatabase(Path file) throws IOException {
    if (!Files.isRegularFile(file)) {
      return;
    }
    var backupFile =
        file.resolveSibling(
            file.getFileName() + ".incompatible-" + BACKUP_STAMP.format(Instant.now()) + ".bak");
    Files.copy(file, backupFile, REPLACE_EXISTING);
    LOG.info("Incompatible database backed up to {}", backupFile);
  }

  public static BundledSchema loadBundledSchema(
      Class<?> owner, String resource, String missingMessage) throws IOException {
    try (var input = Objects.requireNonNull(owner, "owner").getResourceAsStream(resource)) {
      if (input == null) {
        throw new IOException(missingMessage + resource);
      }
      var bytes = input.readAllBytes();
      return new BundledSchema(new String(bytes, UTF_8), Hashing.sha256Hex(bytes));
    }
  }

  public static void deleteDatabase(Path file) throws IOException {
    Files.deleteIfExists(file);
    Files.deleteIfExists(file.resolveSibling(file.getFileName() + "-wal"));
    Files.deleteIfExists(file.resolveSibling(file.getFileName() + "-shm"));
  }

  public static void closeConnectionQuietly(Connection connection, Exception failure) {
    if (connection == null) {
      return;
    }
    try {
      connection.close();
    } catch (SQLException closeError) {
      if (failure != null) {
        failure.addSuppressed(closeError);
      }
    }
  }

  public static boolean isCorruptDatabase(SQLException error) {
    if (!(error instanceof SQLiteException sqlite)) {
      return false;
    }
    var code = sqlite.getResultCode();
    return code == SQLiteErrorCode.SQLITE_NOTADB || code.name().startsWith("SQLITE_CORRUPT");
  }

  public static boolean isSchemaIncompatible(SQLException error) {
    if (isCorruptDatabase(error)) {
      return true;
    }
    if (!(error instanceof SQLiteException sqlite)
        || sqlite.getResultCode() != SQLiteErrorCode.SQLITE_ERROR) {
      return false;
    }
    var message = error.getMessage();
    return message != null && MISSING_SCHEMA_OBJECT.matcher(message).find();
  }

  public record BundledSchema(String sql, String sha256) {}
}
