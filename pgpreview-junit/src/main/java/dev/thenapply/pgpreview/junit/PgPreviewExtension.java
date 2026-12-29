package dev.thenapply.pgpreview.junit;

import dev.thenapply.pgpreview.PgPreview;
import dev.thenapply.pgpreview.PreviewReport;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Path;
import java.time.Duration;
import java.util.stream.Stream;
import org.junit.jupiter.api.extension.ExtensionConfigurationException;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.extension.ParameterResolver;

/** Gives the report to the test. Tests about the same migration and settings share one run. */
public final class PgPreviewExtension implements ParameterResolver {
  private static final ExtensionContext.Namespace SPACE = ExtensionContext.Namespace.create(PgPreviewExtension.class);

  @PgPreviewConfig
  private static final class Defaults {}

  private record Run(String migration, PgPreviewConfig config) {}

  @Override
  public boolean supportsParameter(ParameterContext parameter, ExtensionContext context) {
    return parameter.getParameter().getType() == PreviewReport.class;
  }

  @Override
  public Object resolveParameter(ParameterContext parameter, ExtensionContext context) {
    PgPreviewTest test = context.getRequiredTestMethod().getAnnotation(PgPreviewTest.class);
    if (test == null) throw new ExtensionConfigurationException("Use @PgPreviewTest to receive a PreviewReport");
    Run run = new Run(test.migration(), config(context));
    // Annotations compare by value, so equal settings find the same run.
    return context.getRoot().getStore(SPACE).getOrComputeIfAbsent(run, r -> preview(r, context.getRequiredTestClass().getClassLoader()), PreviewReport.class);
  }

  private static PgPreviewConfig config(ExtensionContext context) {
    PgPreviewConfig own = context.getRequiredTestMethod().getAnnotation(PgPreviewConfig.class);
    for (Class<?> c = context.getRequiredTestClass(); own == null && c != null; c = c.getEnclosingClass()) own = c.getAnnotation(PgPreviewConfig.class);
    return own != null ? own : Defaults.class.getAnnotation(PgPreviewConfig.class);
  }

  private static PreviewReport preview(Run run, ClassLoader loader) {
    PgPreviewConfig c = run.config();
    var b = PgPreview.builder().classLoader(loader).image(c.image()).version(run.migration()).candidate(files(loader, c.locations()))
        .javaMigrations(c.javaMigrations()).bootstrap(files(loader, c.bootstrap())).seed(files(loader, c.seed()))
        .roles(c.roles()).schemas(c.schemas()).timeout(Duration.ofSeconds(c.timeoutSeconds()));
    for (String p : c.placeholders()) {
      int eq = p.indexOf('=');
      if (eq < 1) throw new ExtensionConfigurationException("Write placeholders as name=value: " + p);
      b.placeholder(p.substring(0, eq), p.substring(eq + 1));
    }
    return b.build().run();
  }

  private static Path[] files(ClassLoader loader, String[] names) {
    return Stream.of(names).map(n -> {
      URL url = loader.getResource(n);
      if (url == null) throw new ExtensionConfigurationException("Not on the test classpath: " + n);
      if (!url.getProtocol().equals("file")) throw new ExtensionConfigurationException("It has to be a file or folder, not part of a jar: " + url);
      try {
        return Path.of(url.toURI());
      } catch (URISyntaxException e) {
        throw new ExtensionConfigurationException("Not a usable path: " + url, e);
      }
    }).toList().toArray(Path[]::new);
  }
}
