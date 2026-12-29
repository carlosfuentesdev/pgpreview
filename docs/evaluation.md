# Evaluation on real projects

Measured on 29 December 2026 with PostgreSQL 18 and Flyway 12.11.0, on GitHub's machines. The
workflow is [evaluation.yml](../.github/workflows/evaluation.yml) and the code is in
[evaluation/](../evaluation).

## Method

The versioned SQL migrations of eight open source projects are downloaded at a fixed commit. They
are not copied to this repository, and the results only hold counts and file names. Each migration
is previewed as if it were a pull request on top of the earlier ones.

A second reader applies the same migrations on its own server, without callbacks, writes the whole
tables with `COPY` before and after, and counts the rows that left and came. It shares no code with
the tool. "Agree" means the same counts in the same table.

Java and repeatable migrations are left out.

## Results

| Project | Migrations | Change rows | Tables that agree | Undo verified | With a statement that found no rows |
|---|---:|---:|---:|---:|---:|
| [ministryofjustice/hmpps-interventions-service](https://github.com/ministryofjustice/hmpps-interventions-service/tree/6a637c2c06) | 268 | 95 | 146 of 146 | 268 | 90 |
| [cloudfoundry/uaa](https://github.com/cloudfoundry/uaa/tree/c857c167f9) | 93 | 0 | – | 93 | 37 |
| [MarquezProject/marquez](https://github.com/MarquezProject/marquez/tree/180f37b223) | 81 | 0 | – | 81 | 34 |
| [cloudfoundry/credhub](https://github.com/cloudfoundry/credhub/tree/9f5dae0be6) | 69 | 0 | – | 69 | 32 |
| [DependencyTrack/dependency-track](https://github.com/DependencyTrack/dependency-track/tree/f1f870cf74) | 45 | 0 | – | 45 | 19 |
| [corona-warn-app/cwa-server](https://github.com/corona-warn-app/cwa-server/tree/c61d55f6f8) | 26 | 0 | – | 26 | 3 |
| [conductor-oss/conductor](https://github.com/conductor-oss/conductor/tree/86ffb37d05) | 24 | 0 | – | 24 | 7 |
| [eclipse-hawkbit/hawkbit](https://github.com/eclipse-hawkbit/hawkbit/tree/a9100fc922) | 8 | 0 | – | 8 | 2 |
| **Total** | **614** | **95** | **146 of 146** | **614** | **224** |

- All the previews finished, and every run ended the same with and without watching.
- In the 95 migrations that change rows there were 1,523 rows added, 308 changed and 242 deleted.
  All of them were attributed to the statement that did it.
- Those 95 belong to one project. The others create tables and leave them empty, so their row
  changes only show with invented rows. They add 45 migrations with a visible effect, up to 140.
- In 19 migrations the invented rows made the migration fail. In 11 of them, because it adds a
  mandatory column without a default to a table that could have rows. Real projects may have known
  that their table was empty.
- Nine migrations write values that are different on every run, such as a random identifier. They do
  not count as a difference between the two runs.
- The time depends on the machine that GitHub gives. In three complete runs, a preview took between 7.1
  and 8.0 s in the median and between 11.5 and 24.0 s in the 95th percentile, with three at a time and
  the second reader working on the same machine.

## What this does not prove

These projects were used to find faults and fix them, so the results are not those of an unseen
sample. In the first run the undo worked in 570 of 606 migrations, one project could not be read
because it starts from a baseline file, and two migrations stopped at a materialized view without
data. Random migrations found two more faults after that, in cases that no project had. The
databases are also small: only what the migrations themselves insert.

## Next to static linters

squawk 2.77.0 and eugene 0.8.5 read the same files with their default rules. They look for
statements that are dangerous on a busy table, so this is not a competition:

| | |
|---|---:|
| Migrations with some warning of squawk | 500 |
| Migrations with some warning of eugene | 316 |
| Migrations that change rows without a warning of either | 45 of 95 |

squawk and eugene see problems that pgpreview does not judge, such as a missing `lock_timeout` or a
constraint added without `NOT VALID`. pgpreview shows what happens to the rows, which cannot be
read from the SQL alone.
