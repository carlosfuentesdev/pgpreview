package dev.thenapply.pgpreview.cli;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Finds the project's files, and refuses any path that leads out of it. */
final class Folders {
  private static final Set<String> SKIP = Set.of(".git", ".github", "target", "build", "out", "node_modules", "test");

  private Folders() {}

  /** @return the file or folder, or null when this copy of the project does not have it */
  static Path inside(Path root, String name) {
    Path p;
    try {
      p = Path.of(name);
    } catch (InvalidPathException e) {
      throw new Usage("Not a valid path: " + name);
    }
    Path full = root.resolve(p).normalize();
    if (p.isAbsolute() || !full.startsWith(root.normalize())) throw new Usage("The path must be inside the project: " + name);
    if (!Files.exists(full)) return null;
    try {
      if (!full.toRealPath().startsWith(root.toRealPath())) throw new Usage("The path leads out of the project: " + name);
      if (Files.isDirectory(full)) {
        try (var all = Files.walk(full)) {
          if (all.anyMatch(Files::isSymbolicLink)) throw new Usage("Symbolic links are not followed: " + name);
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return full;
  }

  /** Folders that follow Flyway's convention, relative to the project. */
  static List<String> find(Path root) {
    List<String> found = new ArrayList<>();
    try {
      Files.walkFileTree(root, Set.of(), 9, new SimpleFileVisitor<>() {
        @Override
        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a) {
          if (!dir.equals(root) && SKIP.contains(dir.getFileName().toString())) return FileVisitResult.SKIP_SUBTREE;
          String name = root.relativize(dir).toString().replace('\\', '/');
          if (name.equals("src/main/resources/db/migration") || name.endsWith("/src/main/resources/db/migration")) {
            found.add(name);
            return FileVisitResult.SKIP_SUBTREE;
          }
          return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFileFailed(Path file, IOException e) {
          return FileVisitResult.CONTINUE;
        }
      });
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return found;
  }

  /** Digest of each migration by name, to know if there is anything to preview. */
  static Map<String, String> contents(List<Path> folders) {
    Map<String, String> out = new TreeMap<>();
    for (Path f : folders) {
      try (var all = Files.walk(f)) {
        for (Path p : all.filter(Files::isRegularFile).toList()) {
          out.put(f.relativize(p).toString(), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p))));
        }
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      } catch (NoSuchAlgorithmException e) {
        throw new IllegalStateException(e);
      }
    }
    return out;
  }

  /** Java migrations that sit next to these folders by Flyway's convention; the program cannot run them. */
  static boolean hasJava(Path root, List<String> folders) {
    for (String f : folders) {
      Path java = root.resolve(f.replace("src/main/resources", "src/main/java"));
      if (f.contains("src/main/resources") && Files.isDirectory(java)) {
        try (var all = Files.walk(java)) {
          if (all.anyMatch(p -> p.getFileName().toString().matches("[VR].*__.*\\.(?:java|kt)"))) return true;
        } catch (IOException e) {
          throw new UncheckedIOException(e);
        }
      }
    }
    return false;
  }
}
