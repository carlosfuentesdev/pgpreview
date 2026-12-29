package dev.thenapply.pgpreview;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** A made-up project: some migrations on main and some new ones in the pull request. */
final class Project {
  static final String IMAGE = System.getProperty("pg.image", "postgres:18");

  final Path root;
  final List<String> main = new ArrayList<>();
  final List<String> added = new ArrayList<>();
  private int version;

  Project() {
    try {
      root = Files.createTempDirectory("project");
      Files.createDirectories(root.resolve("main"));
      Files.createDirectories(root.resolve("pr"));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static Project with(String... main) {
    Project p = new Project();
    for (String sql : main) {
      p.main.add(sql);
      String name = "V" + ++p.version + "__main.sql";
      p.file("main/" + name, sql);
      p.file("pr/" + name, sql);
    }
    return p;
  }

  Project add(String sql) {
    added.add(sql);
    return file("pr/V" + ++version + "__new.sql", sql);
  }

  Project file(String name, String text) {
    try {
      Files.writeString(root.resolve(name), text);
      return this;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  Path path(String name) {
    return root.resolve(name);
  }

  PgPreview.Builder preview() {
    return PgPreview.builder().image(IMAGE).baseline(root.resolve("main")).candidate(root.resolve("pr"));
  }

  PreviewReport run() {
    return preview().build().run();
  }
}
