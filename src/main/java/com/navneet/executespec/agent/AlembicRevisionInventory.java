package com.navneet.executespec.agent;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Optional;
import java.util.regex.Pattern;

/** A planned revision may not replace an existing file or reuse an occupied numeric sequence. */
final class AlembicRevisionInventory {
  private static final Pattern NUMBER = Pattern.compile("^(\\d+)[_-].+\\.py$");

  private AlembicRevisionInventory() {}

  static Optional<String> conflict(Plan plan, Path root) {
    var heads = new HashMap<Path, BigInteger>();
    var assigned = new HashSet<Path>();
    for (var task : plan.tasks()) {
      if (task.touchesFiles() == null) continue;
      for (String file : task.touchesFiles()) {
        if (file == null) continue;
        String path = file.replace('\\', '/');
        if (!("/" + path).contains("/alembic/versions/")
            || !path.endsWith(".py")
            || path.endsWith("/__init__.py")) continue;
        Path revision = Path.of(path);
        if (revision.isAbsolute()
            || revision.startsWith("..")
            || !revision.equals(revision.normalize())
            || root == null)
          return Optional.of("Alembic revision requires an unambiguous workspace-relative path");
        Path base = root.toAbsolutePath().normalize();
        Path parent = base;
        for (Path segment : revision.getParent()) {
          parent = parent.resolve(segment);
          if (Files.isSymbolicLink(parent))
            return Optional.of("Alembic revision directory is a symbolic link");
        }
        Path target = parent.resolve(revision.getFileName());
        if (!Files.notExists(target, LinkOption.NOFOLLOW_LINKS))
          return Optional.of(
              "Preserve existing Alembic history and add a new revision instead of " + path);
        var match = NUMBER.matcher(revision.getFileName().toString());
        if (!match.matches()) continue;
        var proposed = new BigInteger(match.group(1));
        var head = heads.computeIfAbsent(parent, AlembicRevisionInventory::head);
        if (proposed.compareTo(head) <= 0)
          return Optional.of("Alembic revision " + path + " must use a number above " + head);
        if (!assigned.add(parent.resolve(proposed.toString())))
          return Optional.of("Duplicate numeric Alembic revision " + proposed);
      }
    }
    return Optional.empty();
  }

  static int maximum(Path root, String prefix) {
    if (root == null) return 0;
    Path relative = Path.of(prefix);
    if (relative.isAbsolute()
        || relative.startsWith("..")
        || !relative.equals(relative.normalize()))
      throw new IllegalArgumentException("Ambiguous migration prefix");
    var directory = root.toAbsolutePath().normalize();
    for (Path segment : relative) {
      directory = directory.resolve(segment);
      if (Files.isSymbolicLink(directory))
        throw new IllegalArgumentException("Symbolic migration directory");
    }
    return head(directory).max(BigInteger.ZERO).intValueExact();
  }

  private static BigInteger head(Path directory) {
    if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) return BigInteger.valueOf(-1);
    try (var paths = Files.list(directory)) {
      return paths
          .map(p -> NUMBER.matcher(p.getFileName().toString()))
          .filter(java.util.regex.Matcher::matches)
          .map(m -> new BigInteger(m.group(1)))
          .max(BigInteger::compareTo)
          .orElse(BigInteger.valueOf(-1));
    } catch (IOException unavailable) {
      throw new UncheckedIOException("Cannot inspect Alembic history", unavailable);
    }
  }
}
