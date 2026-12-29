package dev.thenapply.pgpreview.internal;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/** Everything the engine needs, already checked. */
public record Settings(
    String image,
    List<Path> baseline,
    List<Path> candidate,
    String version,
    List<Path> bootstrap,
    List<Path> seed,
    List<String> roles,
    Map<String, String> placeholders,
    boolean placeholderReplacement,
    List<String> schemas,
    String historyTable,
    boolean outOfOrder,
    boolean mixed,
    boolean superuser,
    Boolean isolation,
    boolean synthetic,
    boolean undo,
    Duration timeout,
    int maxRows,
    ClassLoader classLoader,
    List<String> javaPackages) {}
