<div align="center">

# 🔍 pgpreview

**Mira qué filas cambia de verdad una migración de PostgreSQL antes de fusionarla.**
En una pull request, arranca un PostgreSQL temporal, aplica las migraciones de Flyway que ya están en
la rama principal, después las nuevas, y comenta lo que ha pasado: las filas antes y después, el
esquema, los bloqueos, las tablas reescritas y un script de vuelta atrás ya probado.

[Inicio rápido](#inicio-rápido) · [Qué enseña](#qué-enseña) · [Opciones](#opciones) · [JUnit](#en-tus-pruebas) · [Probado con proyectos reales](#probado-con-proyectos-reales) · [Límites](#límites) · [English](README.md)

</div>

## Por qué

Quien revisa una migración lee su SQL, no su efecto. Esta línea parece inofensiva:

```sql
UPDATE course SET topics = 'Git, Docker, Testing, Java, SQL, Linux, Containers' WHERE id = 12;
```

Añade «Containers». También quita «Continuous integration», que otra migración había añadido
después de que se escribiera esta. Las pruebas pasan, porque nada se ha roto. pgpreview compara las
filas y lo dice:

> **⚠ `course` · id 12 · `topics`: se quita 1 elemento** · línea 2
>
> | | |
> |---|---|
> | Quitado | `Continuous integration` |
> | Añadido | `Containers` |
> | Sin cambios | 6 elementos |

Las herramientas que analizan el SQL, como [squawk](https://squawkhq.com) o
[eugene](https://github.com/kaaveland/eugene), responden a otra pregunta: si la sentencia es segura
en una tabla con mucho uso. Se complementan bien con esta.

## Inicio rápido

```yaml
# .github/workflows/migrations.yml
name: migrations
on:
  pull_request:
    paths: ['**/db/migration/**']
permissions:
  contents: read
  pull-requests: write
jobs:
  preview:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v7
      - uses: carlosfuentesdev/pgpreview@v0.1.0
        with: {language: es}
```

Necesita una máquina Linux con Docker y Java 21 o posterior; las de GitHub tienen los dos. Si hay una
sola carpeta `src/main/resources/db/migration`, no hace falta configurar nada más. También puede ser
un paso más de un job que ya tengas.

**Pull requests desde forks.** Este modo no las comenta, porque GitHub les da un token de solo
lectura; el resultado queda en el resumen del job. Si las recibes, usa
[dos flujos](docs/forks.md) (en inglés): uno ejecuta las migraciones sin permisos y el otro solo
escribe el comentario.

## Qué enseña

| | Cómo lo sabe |
|---|---|
| Filas añadidas, cambiadas y borradas | Compara las tablas completas antes y después |
| Qué sentencia lo hizo | Sigue cada fila en el registro de escritura (WAL), también a través de borrados en cascada y triggers |
| Elementos de una lista, rutas de un JSON, palabras de un texto | Compara dentro del valor |
| Cambios de esquema | Compara el catálogo |
| Bloqueos y tablas reescritas | Los mira después de cada sentencia, en el servidor real. No sabe cuánto durarían en producción |
| Vuelta atrás | Escribe el script, lo ejecuta en una copia y compara esquema y filas con el original |
| Sentencias que no encontraron filas | Avisa de que el resultado no prueba nada y repite con filas inventadas, señaladas como tales |

Después ejecuta otra vez las migraciones sin observar nada y comprueba que terminan igual.

## Opciones

En `.pgpreview.yml`, que se lee de la rama base para que una pull request no pueda relajarlo:

```yaml
image: postgres:16            # la versión que usas en producción; de la 15 a la 19
language: es                  # o en
seed: [db/sample.sql]         # filas para la vista previa; nunca una copia de producción
roles: [reporting]            # roles que nombran tus sentencias GRANT
rules:
  delete: [customer, 'order*']   # tablas de las que ninguna migración puede borrar filas
  list-loss: true                # ninguna lista puede perder elementos
  block-reads: true              # nada puede parar las lecturas de una tabla con filas
  undo: true                     # el script de vuelta atrás tiene que funcionar
```

Si se incumple una regla, la comprobación falla. Para aceptar un caso, escribe el motivo en la
migración; el comentario siempre lo enseña:

```sql
-- pgpreview: allow delete on customer: duplicados del importador antiguo
```

<details><summary>Todas las opciones</summary>

| Opción | Por defecto | |
|---|---|---|
| `image` | `postgres:18` | Cualquier imagen basada en la oficial, como `pgvector/pgvector:pg18` |
| `migrations` | se busca | Carpetas, si hay varias |
| `bootstrap` | | SQL que se ejecuta al principio como superusuario: extensiones, roles |
| `seed` | | SQL que se ejecuta después de las migraciones de la rama principal |
| `roles`, `schemas`, `placeholders`, `history-table`, `out-of-order`, `mixed`, `placeholder-replacement` | como en Flyway | |
| `rules` | ninguna | `delete`, `update`, `drop`, `list-loss`, `rewrite`, `block-reads` y `block-writes` admiten `true` o una lista de tablas. Además, `max-rows: 500` y `undo: true` |
| `show`, `hide` | | Nombres `tabla.columna` cuyos valores se enseñan o se ocultan siempre |
| `synthetic`, `undo` | `true` | Quitan las filas inventadas o la vuelta atrás |
| `superuser` | `false` | Ejecuta las migraciones como superusuario. Solo si te fías de todos los autores |
| `isolated` | si se puede | `true` exige un contenedor sin internet; `false` lo evita |
| `timeout-seconds` | `300` | |
| `language` | `en` | |

Entradas de la acción: `config`, `comment`, `language`, `upload`, `undo-script`, `token`.
Salidas: `changed` y `passed`.

</details>

## En tus pruebas

La acción solo ejecuta SQL. Para las migraciones en Java, o para fijar lo que debe hacer una
migración, hay una extensión que funciona con JUnit 5 y 6:

```xml
<dependency>
  <groupId>dev.thenapply</groupId>
  <artifactId>pgpreview-junit</artifactId>
  <version>0.1.0</version>
  <scope>test</scope>
</dependency>
```

```java
@PgPreviewTest(migration = "42")
void addsOneTopicAndLosesNone(PreviewReport report) {
  assertThat(report).onlyChanges("course").undoVerified();
  assertThat(report).table("course").row(12).column("topics").added("Containers").removed();
}
```

Usa el Flyway de tu proyecto, 12 o 13. Sin JUnit, `dev.thenapply:pgpreview` ofrece lo mismo con
`PgPreview.builder()`.

## Probado con proyectos reales

Resultados con ocho proyectos de código abierto: en preparación.

## Datos personales

Una pull request es mal sitio para enseñar el correo de alguien. Los valores que vienen de tus
ficheros `seed` se ocultan. Los que están escritos en las migraciones se enseñan, porque ya están en
el repositorio, salvo en columnas con nombre de dato personal (`email`, `phone`, `iban`…) o cuando
parecen una dirección de correo, una tarjeta, un token o un documento de identidad. Es una ayuda, no
una garantía.

## Límites

- Enseña el efecto sobre las filas que tiene. No conoce tus datos de producción, su tamaño ni cuánto
  duraría allí un bloqueo.
- Con tablas vacías no puede probar nada. Las filas inventadas solo enseñan qué tipo de efecto cabe
  esperar.
- La vuelta atrás se comprueba con los datos de la vista previa. Con otras filas podría no servir.
- PostgreSQL 15 a 19 y migraciones SQL o Java de Flyway de código abierto. Ni Liquibase ni MySQL.
- No sigue objetos grandes, tablas foráneas ni nada que esté fuera de la base de datos.
- Las migraciones que necesitan un superusuario fallan, salvo que lo permitas.
- En Docker Desktop (Windows y macOS) no se puede aislar el contenedor de internet.

En [SECURITY.md](SECURITY.md) (en inglés) se explica cómo se protege de una pull request hostil.

## Desarrollo

`mvn verify` necesita Java 21 y Docker. El CI lo ejecuta en PostgreSQL 15 a 19, Flyway 12 y 13,
JUnit 5 y 6, y Java 21 y 25, con migraciones al azar cuyo resultado se compara con un segundo lector
que no comparte código con el primero. La memoria del proyecto está en
[PDF](docs/memoria/memoria.pdf).

## Licencia

MIT, © Carlos Fuentes Navarro. Forma parte de [Then Apply](https://thenapply.dev).
