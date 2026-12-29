package dev.thenapply.pgpreview.junit;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Settings for the {@link PgPreviewTest} methods of a class, or for one of them. */
@Documented
@Inherited
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
public @interface PgPreviewConfig {
  /** Docker image. Use the version that runs in production. */
  String image() default "postgres:18";

  /** Folders with migrations, on the test classpath. */
  String[] locations() default "db/migration";

  /** Packages with Java migrations. */
  String[] javaMigrations() default {};

  /** SQL files on the classpath that a superuser runs first. */
  String[] bootstrap() default {};

  /** SQL files on the classpath with test rows, loaded before the migration under test. */
  String[] seed() default {};

  /** Roles that the migrations mention. */
  String[] roles() default {};

  String[] schemas() default {};

  /** Flyway placeholders, each one as "name=value". */
  String[] placeholders() default {};

  int timeoutSeconds() default 300;
}
