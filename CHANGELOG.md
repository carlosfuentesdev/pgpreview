# Changelog

This project follows [Semantic Versioning](https://semver.org/).

## 0.1.0 - not published yet

First version.

- Preview of new Flyway migrations on a throwaway PostgreSQL 15 to 19: rows added, changed and
  deleted, with the statement that did it.
- Differences inside a value: items of a list, paths of a JSON, words of a text.
- Schema changes, locks that each statement took, tables rewritten and scanned.
- Undo script, tried on a copy and compared with the original database.
- Rules that fail the check, with written exceptions.
- Second run without watching, to confirm that the preview did not change the result.
- Invented rows, labelled as such, when the tables of the project are empty.
- Java API, JUnit extension and GitHub Action, with comments in English or Spanish.
