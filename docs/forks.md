# Pull requests from forks

GitHub gives a read-only token to the workflows that start from a fork, so the job that runs the
migrations cannot comment. The answer is not `pull_request_target`: that would run the SQL of a
stranger in a job with your permissions, and the action refuses it. Use two workflows.

The first one runs the migrations without any permission and keeps the result:

```yaml
# .github/workflows/migrations.yml
name: migrations
on:
  pull_request:
    paths: ['**/db/migration/**']
permissions:
  contents: read
jobs:
  preview:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v7
      - uses: carlosfuentesdev/pgpreview@v0.1.1
        with:
          comment: false
          upload: true
```

The second one starts when the first ends, always with the version of the file that is on the main
branch. It downloads the result and writes the comment, without running anything from the fork:

```yaml
# .github/workflows/migrations-comment.yml
name: migrations comment
on:
  workflow_run:
    workflows: [migrations]
    types: [completed]
permissions:
  actions: read
  pull-requests: write
jobs:
  comment:
    if: github.event.workflow_run.event == 'pull_request' && github.event.workflow_run.conclusion != 'cancelled'
    runs-on: ubuntu-latest
    steps:
      - uses: carlosfuentesdev/pgpreview@v0.1.1
```

It finds the pull request by asking GitHub, not by reading it from the result. Even so, the author
of a fork controls the job that makes the result and could alter it, so the comment says it.
