<div align="center">

# 🔍 pgpreview

**See which rows a PostgreSQL migration really changes, before you merge it.**
In a pull request, it starts a throwaway PostgreSQL, applies the Flyway migrations that are already
on the main branch, then the new ones, and comments what happened: rows before and after, schema,
locks, rewritten tables, and an undo script that has been tried.

[Quick start](#quick-start) · [What it shows](#what-it-shows) · [Options](#options) · [JUnit](#in-your-tests) · [Tested on real projects](#tested-on-real-projects) · [Limits](#limits) · [Español](README.es.md)

</div>

## Why

A reviewer reads the SQL of a migration, not its effect. This line looks harmless:

```sql
UPDATE course SET topics = 'Git, Docker, Testing, Java, SQL, Linux, Containers' WHERE id = 12;
```

It adds "Containers". It also drops "Continuous integration", which another migration had added
since this one was written. The tests pass, because nothing is broken. pgpreview compares the rows
and says it:

> **⚠ `course` · id 12 · `topics`: 1 item is removed** · line 1
>
> | | |
> |---|---|
> | Removed | `Continuous integration` |
> | Added | `Containers` |
> | Unchanged | 6 items |

The example, with the whole comment, is in [a pull request of this repository](https://github.com/carlosfuentesdev/pgpreview/pull/4).

Linters such as [squawk](https://squawkhq.com) or [eugene](https://github.com/kaaveland/eugene)
answer another question, whether the statement is safe to run on a busy table. They work well
together with this.

## Quick start

> Version 0.1.0 is not available yet: what follows will work when it is published.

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
```

It needs a Linux runner with Docker and Java 21 or later; GitHub's have both. With one
`src/main/resources/db/migration` folder there is nothing else to configure. It can also be a step
of a job you already have. In this repository, with one or two new
migrations, it took between 12 and 23 seconds, including the download of the PostgreSQL image.

**Pull requests from forks.** This mode does not comment on them, because GitHub gives them a
read-only token; the result stays in the job summary. If you receive them, use
[two workflows](docs/forks.md): one runs the migrations without permissions, and the other only
writes the comment.

## What it shows

| | How it knows |
|---|---|
| Rows added, changed and deleted | It compares the complete tables before and after |
| Which statement did it | It follows every row in the write-ahead log, also through cascades and triggers |
| Items of a list, paths of a JSON, words of a text | It compares inside the value |
| Schema changes | It compares the catalog |
| Locks and rewritten tables | It looks at them after each statement, on the real server. For how long they last in production, it does not know |
| Undo | It writes the script, runs it on a copy, and compares schema and rows with the original |
| Statements that found no rows | It says that the result proves nothing, and tries again with invented rows, labelled as such |

It then runs the migrations again with nobody watching and checks that the end is the same.

## Options

In `.pgpreview.yml`, which is read from the base branch, so a pull request cannot relax it. The first
time, when the base branch does not have the file yet, the one in the pull request is used and the
comment says so; that one cannot turn on `superuser` or turn off `isolated`.

```yaml
image: postgres:16            # the version you use in production; 15 to 19
language: en                  # or es
seed: [db/sample.sql]         # rows for the preview; never a copy of production
roles: [reporting]            # roles that your GRANT statements mention
rules:
  delete: [customer, 'order*']   # tables that no migration may delete rows from
  list-loss: true                # no list may lose items
  block-reads: true              # nothing may stop reads of a table that has rows
  undo: true                     # the undo script must work
```

A rule that is broken fails the check. To accept one case, write the reason in the migration; the
comment always shows it:

```sql
-- pgpreview: allow delete on customer: duplicates of the old importer
```

<details><summary>All the options</summary>

| Option | Default | |
|---|---|---|
| `image` | `postgres:18` | Any image based on the official one, such as `pgvector/pgvector:pg18` |
| `migrations` | found | Folders, if there are several |
| `bootstrap` | | SQL that runs first as superuser: extensions, roles. The files must already be on the base branch |
| `seed` | | SQL that runs after the migrations of the main branch |
| `roles`, `schemas`, `placeholders`, `history-table`, `out-of-order`, `mixed`, `placeholder-replacement` | as in Flyway | |
| `rules` | none | `delete`, `update`, `drop`, `list-loss`, `rewrite`, `block-reads`, `block-writes` take `true` or a list of tables. Also `max-rows: 500` and `undo: true` |
| `show`, `hide` | | `table.column` names whose values are always shown or hidden |
| `synthetic`, `undo` | `true` | Turn off the invented rows or the undo |
| `superuser` | `false` | Run the migrations as superuser. Only if you trust every author |
| `isolated` | when possible | `true` demands a container without internet; `false` avoids it |
| `timeout-seconds` | `300` | |
| `language` | `en` | |

Inputs of the action: `config`, `comment`, `language`, `upload`, `undo-script`, `token`.
Outputs: `changed` and `passed`.

</details>

## In your tests

The action only runs SQL. For Java migrations, or to fix what a migration must do, there is a JUnit
extension that works with JUnit 5 and 6:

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

It uses the Flyway of your project, 12 or 13. Without JUnit, `dev.thenapply:pgpreview` has the same
through `PgPreview.builder()`.

## Tested on real projects

On 29 December 2026 the versioned SQL migrations of eight open source projects were previewed, each
one as if it were a pull request on top of the earlier ones: **614 migrations and 2,364 statements**.

| | |
|---|---:|
| Previews that finished | 614 of 614 |
| Tables with changed rows that agree with an independent reader | 146 of 146 |
| Changed rows attributed to their statement | 2,073 of 2,073 |
| Runs that ended the same without watching | 614 of 614 |
| Undo scripts verified on a copy | 614 of 614 |
| Migrations that change rows, counting only the data the projects bring | 95 |
| The same, adding the invented rows | 140 |
| Migrations where some statement found no rows, and the report says so | 224 |

Two things to read with care. The 95 migrations that change rows belong to a single project, because
the others do not put data in their migrations. And these projects were used to find and fix faults
of pgpreview: in the first run the undo worked in 570 of 606. Nine migrations write values that change on every run, such
as a random identifier; they do not count as a difference. The method, the projects and what squawk and
eugene say about the same files are in [docs/evaluation.md](docs/evaluation.md).

## Personal data

A pull request is a bad place to show somebody's e-mail address. Values that come from your `seed`
files are hidden. Values written in the migrations are shown, because they are already in the
repository, except in columns that sound personal (`email`, `phone`, `iban`…) or when they look
like an address, a card, a token or a document number. This is a help, not a guarantee.

## Limits

- It shows the effect on the rows it has. It does not know your production data, its size, or how
  long a lock will last there.
- With empty tables it cannot prove anything. The invented rows only show what kind of effect to
  expect.
- The undo script is checked with the data of the preview. With other rows it may not be right.
- PostgreSQL 15 to 19 and SQL or Java migrations of open source Flyway. No Liquibase, no MySQL. The
  action brings its own Flyway, 12.11.0; the library uses yours.
- It does not follow large objects, foreign tables or anything outside the database.
- Migrations that need a superuser fail unless you allow it.
- On Docker Desktop (Windows and macOS) the container cannot be isolated from the internet.

How it is protected against a hostile pull request is in [SECURITY.md](SECURITY.md).

## Development

`mvn verify` needs Java 21 and Docker. CI runs it on PostgreSQL 15 to 19, Flyway 12 and 13, JUnit 5
and 6, and Java 21 and 25, with random migrations whose result is compared with a second reader
that shares no code with the first. The project report is in
[PDF, in Spanish](docs/memoria/memoria.pdf).

## License

MIT, © Carlos Fuentes Navarro. Part of [Then Apply](https://thenapply.dev).
