package dev.thenapply.pgpreview.report;

import java.util.HashMap;
import java.util.Map;

/** The words of the comment, in English and Spanish. "one|many" forms are chosen by the first number. */
final class Texts {
  private static final Map<String, String[]> ALL = new HashMap<>();

  private static void add(String key, String english, String spanish) {
    ALL.put(key, new String[] {english, spanish});
  }

  static {
    add("migrations", "%d new migration|%d new migrations", "%d migración nueva|%d migraciones nuevas");
    add("warnings", "%d warning|%d warnings", "%d aviso|%d avisos");
    add("migration", "The migration", "La migración");
    add("failed", "%s fails", "%s falla");
    add("failedNote", "Nothing else is reported, because the change did not finish.", "No se informa de nada más, porque el cambio no terminó.");
    add("atLine", "line %d|line %d", "línea %d|línea %d");
    add("more", "and %d more|and %d more", "y %d más|y %d más");
    add("noRows", "does not change any row.", "no cambia ninguna fila.");
    add("noRowsSeen", "shows no change in the rows, but that proves nothing: see below.", "no muestra cambios en las filas, pero eso no prueba nada: se explica abajo.");
    add("rowsChanged", "changes %d row:|changes %d rows:", "cambia %d fila:|cambia %d filas:");
    add("table", "Table", "Tabla");
    add("added", "Added", "Añadidas");
    add("changed", "Changed", "Cambiadas");
    add("removed", "Deleted", "Borradas");
    add("via", "(through %s)", "(a través de %s)");
    add("moreTables", "and %d more table|and %d more tables", "y %d tabla más|y %d tablas más");
    add("allowed", "Exception accepted in", "Excepción aceptada en");
    add("reason", "Reason", "Motivo");
    add("broken", "Rule broken in", "Regla incumplida en");
    add("howToAllow", "To accept it, add this to the migration:", "Para aceptarlo, añade a la migración:");
    add("why", "reason", "motivo");
    add("rule.delete", "rows are deleted", "se borran filas");
    add("rule.update", "rows are changed", "se cambian filas");
    add("rule.drop", "data is dropped", "se elimina una tabla o columna");
    add("rule.list-loss", "values lose elements", "hay valores que pierden elementos");
    add("rule.rewrite", "the table is rewritten", "la tabla se reescribe");
    add("rule.block-reads", "reads are blocked", "se bloquean las lecturas");
    add("rule.block-writes", "writes are blocked", "se bloquean las escrituras");
    add("rule.max-rows", "too many rows change", "cambian demasiadas filas");
    add("rule.undo", "it cannot be undone", "no se puede deshacer");
    add("lostTable", "Table %s is dropped with %d row|Table %s is dropped with %d rows", "Se elimina la tabla %s con %d fila|Se elimina la tabla %s con %d filas");
    add("lostColumn", "Column %s is dropped with %d value|Column %s is dropped with %d values", "Se elimina la columna %s con %d valor|Se elimina la columna %s con %d valores");
    add("alteredValues", "The new definition of %s alters %d value:|The new definition of %s alters %d values:", "La nueva definición de %s altera %d valor:|La nueva definición de %s altera %d valores:");
    add("itemsLost", "%d item is removed|%d items are removed", "se quita %d elemento|se quitan %d elementos");
    add("valueLost", "part of the value is lost", "se pierde parte del valor");
    add("moreUpdated", "%d more changed row|%d more changed rows", "%d fila cambiada más|%d filas cambiadas más");
    add("moreColumns", "and %d more column|and %d more columns", "y %d columna más|y %d columnas más");
    add("notListed", "%d more not listed.|%d more not listed.", "%d más sin mostrar.|%d más sin mostrar.");
    add("key", "Key", "Clave");
    add("noKey", "no key", "sin clave");
    add("columns", "Columns", "Columnas");
    add("values", "Values", "Valores");
    add("hidden", "Value hidden: it may be personal data.", "Valor oculto: puede ser un dato personal.");
    add("hiddenShort", "hidden", "oculto");
    add("becomesNull", "it becomes null", "pasa a ser nulo");
    add("gone", "Removed", "Quitado");
    add("new", "Added", "Añadido");
    add("order", "Order", "Orden");
    add("reordered", "changed", "cambia");
    add("same", "Unchanged", "Sin cambios");
    add("items", "%d item|%d items", "%d elemento|%d elementos");
    add("words", "%d word|%d words", "%d palabra|%d palabras");
    add("path", "Path", "Ruta");
    add("before", "Before", "Antes");
    add("after", "After", "Después");
    add("empty", "empty", "vacío");
    add("unstable", "This value is different each time the migration runs, so production will get another one.", "Este valor cambia cada vez que se ejecuta la migración: en producción saldrá otro.");
    add("inconclusive", "%d statement found nothing to work on.|%d statements found nothing to work on.", "%d sentencia no encontró filas sobre las que actuar.|%d sentencias no encontraron filas sobre las que actuar.");
    add("inconclusiveWhy", "The tables were empty or nothing matched, so this preview cannot tell what they do in production.", "Las tablas estaban vacías o nada coincidía, así que esta vista previa no puede decir qué harán en producción.");
    add("synthetic", "With invented rows in %d empty table|With invented rows in %d empty tables", "Con filas inventadas en %d tabla vacía|Con filas inventadas en %d tablas vacías");
    add("syntheticFails", "With invented rows, the migration fails", "Con filas inventadas, la migración falla");
    add("syntheticNote", "These rows are synthetic. They only show the kind of effect to expect.", "Estas filas son sintéticas. Solo enseñan qué tipo de efecto cabe esperar.");
    add("syntheticReal", "The invented rows are valid in today's tables, so real rows could make it fail in the same way.", "Las filas inventadas son válidas en las tablas de hoy, así que con filas reales podría fallar igual.");
    add("syntheticFormat", "The invented text does not have the format that the migration expects, so this failure proves nothing.", "El texto inventado no tiene el formato que espera la migración, así que este fallo no prueba nada.");
    add("syntheticNothing", "Nothing changed with them either.", "Con ellas tampoco cambia nada.");
    add("example", "Example", "Ejemplo");
    add("deletedRows", "%d deleted row|%d deleted rows", "%d fila borrada|%d filas borradas");
    add("insertedRows", "%d added row|%d added rows", "%d fila añadida|%d filas añadidas");
    add("schemaLocks", "Schema and locks", "Esquema y bloqueos");
    add("somethingBlocks", "some locks stop reads and writes", "algún bloqueo impide leer y escribir");
    add("object", "Object", "Objeto");
    add("change", "Change", "Cambio");
    add("isNew", "new", "nuevo");
    add("isGone", "removed", "eliminado");
    add("renamed", "renamed from %s", "antes se llamaba %s");
    add("line", "Line", "Línea");
    add("statement", "Statement", "Sentencia");
    add("lock", "Strongest lock", "Bloqueo más fuerte");
    add("prevents", "Others cannot", "Impide a los demás");
    add("rewrites", "Rewrites", "Reescribe");
    add("scans", "Full scan", "Recorre entera");
    add("no", "no", "no");
    add("sampled", "(sampled)", "(muestreado)");
    add("locksNote", "Locks last until the migration commits. How long that takes in production depends on its size, which is unknown here.", "Los bloqueos duran hasta que la migración confirma. Cuánto será en producción depende de su tamaño, que aquí no se conoce.");
    add("blocks.NOTHING", "nothing relevant", "nada relevante");
    add("blocks.SCHEMA_CHANGES", "change the schema", "cambiar el esquema");
    add("blocks.WRITES", "write", "escribir");
    add("blocks.READS_AND_WRITES", "read or write", "leer ni escribir");
    add("undoVerified", "Undo: checked.", "Vuelta atrás: comprobada.");
    add("undoVerifiedNote", "Undoing the changes on a copy gave back the same schema and the same rows.", "Al deshacer los cambios en una copia, el esquema y las filas quedaron como antes.");
    add("undoNotChecked", "Undo: not checked.", "Vuelta atrás: sin comprobar.");
    add("undoNotPossible", "Undo: not possible automatically.", "Vuelta atrás: no es posible de forma automática.");
    add("before.migrations", "%d earlier migration|%d earlier migrations", "%d migración previa|%d migraciones previas");
    add("before.rows", "%d row to start with|%d rows to start with", "%d fila de partida|%d filas de partida");
    add("data.migrations", "the data comes only from the migrations, not from production", "los datos salen solo de las migraciones, no de producción");
    add("data.seed", "the data comes from the migrations and the project's test rows, not from production", "los datos salen de las migraciones y de las filas de prueba del proyecto, no de producción");
    add("explained", "%d of %d tables explained by the log|%d of %d tables explained by the log", "%d de %d tablas explicadas por el diario|%d de %d tablas explicadas por el diario");
    add("differs", "a second run without watching ended differently", "una segunda ejecución sin observar terminó distinta");
    add("unstableColumns", "values that change on every run: %s", "valores que cambian en cada ejecución: %s");
    add("notIsolated", "container with internet access", "contenedor con acceso a internet");
    add("kind.schema", "schema", "esquema");
    add("kind.extension", "extension", "extensión");
    add("kind.type", "type", "tipo");
    add("kind.sequence", "sequence", "secuencia");
    add("kind.table", "table", "tabla");
    add("kind.column", "column", "columna");
    add("kind.constraint", "constraint", "restricción");
    add("kind.index", "index", "índice");
    add("kind.view", "view", "vista");
    add("kind.materialized view", "materialized view", "vista materializada");
    add("kind.function", "function", "función");
    add("kind.trigger", "trigger", "trigger");
    add("kind.policy", "policy", "política");
    add("kind.comment", "comment", "comentario");
    add("kind.grant", "grant", "permiso");
    add("cut", "_Some sections did not fit here. The job summary has the complete report._", "_Algunos apartados no cabían aquí. El resumen del job tiene el informe completo._");
  }

  private final int language;

  private Texts(int language) {
    this.language = language;
  }

  static Texts of(String language) {
    return new Texts("es".equalsIgnoreCase(language) ? 1 : 0);
  }

  /** The reasons come from the engine in English; PostgreSQL's own messages stay as they are. */
  String reason(String s) {
    if (language == 0) return s;
    for (var e : ALL.entrySet()) {
      if (e.getKey().startsWith("kind.") && s.startsWith(e.getValue()[0] + " ") && s.matches(".* (?:is missing|is different|is left over)")) {
        s = e.getValue()[1] + s.substring(e.getValue()[0].length());
        break;
      }
    }
    return s.replaceFirst(" is missing$", ": falta").replaceFirst(" is different$", ": queda distinto").replaceFirst(" is left over$", ": sobra")
        .replaceFirst("^the rows of (.*) are different$", "las filas de $1 quedan distintas").replaceFirst("^a sequence is at another position$", "una secuencia queda en otra posición")
        .replaceFirst("^More than (\\d+) rows changed\\.$", "Cambiaron más de $1 filas.").replaceFirst("^A row could not be found again: ", "No se encontró de nuevo una fila: ")
        .replaceFirst("^The undo script could not be written\\.$", "No se pudo escribir el script.");
  }

  String s(String key) {
    String[] v = ALL.get(key);
    if (v == null) throw new IllegalArgumentException("No text for " + key);
    return v[language];
  }

  String f(String key, Object... args) {
    String[] forms = s(key).split("\\|");
    boolean one = true;
    for (Object a : args) {
      if (a instanceof Number n) {
        one = n.longValue() == 1;
        break;
      }
    }
    return String.format(java.util.Locale.ROOT, forms.length > 1 && !one ? forms[1] : forms[0], args);
  }
}
