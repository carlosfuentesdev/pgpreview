# Security

Please report security problems privately through
[GitHub security advisories](https://github.com/carlosfuentesdev/pgpreview/security/advisories/new),
not in a public issue. Useful examples: SQL that leaves the container, text in a migration that
breaks out of the comment, or a personal value that the report shows.

Do not include real personal data in a report; invented values reproduce the same problem.

## What is protected, and what is not

The author of a pull request chooses the SQL, the names and the values, so all of them are treated
as hostile.

- The migrations run in a container that is destroyed at the end, as a database role without
  superuser. They cannot run programs, read files of the server or load extensions that need more
  rights, unless the project turns `superuser` on.
- On Linux the container has no way out to the internet. It can still reach ports that are open on
  the machine that runs Docker.
- The action refuses to run on `pull_request_target`, and does not comment on pull requests from
  forks in the single-job mode. The two-workflow mode comments without running anything from the
  fork. There, the author of the fork could alter the report itself, and the comment says so.
- The options are read from the base branch, so a pull request cannot relax its own rules. If the
  base branch has no options file yet, the one in the pull request is used and the comment says so.
  Its author then chooses the image and the rules, but `superuser: true` and `isolated: false` are
  refused. The `bootstrap` files, which run as superuser, always come from the base branch. The
  exceptions written in a migration are always shown in the comment.
- Hiding personal data is a help, not a guarantee. Do not feed the preview with production data.
- The undo script holds the real values. It is only written if you ask for it.

Releases are built by GitHub Actions and carry an attestation of where they come from:

```bash
gh attestation verify pgpreview-cli-0.1.1-all.jar --repo carlosfuentesdev/pgpreview
```
