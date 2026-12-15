# Plan DSL

A plan is a Kotlin script (`.kts`) that runs batch work over the database, the Ghidra projects
and the module jars: create a project, import binaries as programs, run a module over many
programs, keep the results worth keeping. It is the batch counterpart of clicking through
those same things one at a time — use it when the work is "over 20 000 files", not "over this
one binary".

## Running a plan

Inside an agent conversation, use the `run_plan` tool (`path` or `code`; pure code is saved to
`plans/` in the conversation workspace first). It runs the plan in its own JVM, streams the
console output, and takes `background: true` for long runs; `background_tasks` then reports
status, elapsed time and output. The CLI form below is what the tool launches:

```shell
cd /home/akiba/akiba_framework        # `ghidra_projects` is resolved from the working directory
bin/akiba -c <main-config.json>@/main --db-password "$(cat ~/.akiba/db_password)" -p plan.kts
```

- `-p <file.kts>` — the plan script. Only Kotlin scripts are plans; there is no JSON form.
- `-c <file>@<json-path>` — the same main configuration the server and worker use: the daemon
  identity (`username` / `password`), `usingInstance`, `sqlSource`, `withGhidraProject`. A JSON
  file whose whole document is the config is `-c file.json`; the server's own config files wrap
  it under `main`, hence the `@/main`.
- `--db-password` (and `--db-host`, `--db-port`, `--db-name`, `--db-user` when they differ) — the
  Postgres password for the project index. Without it the plan still runs project verbs, but any
  `programs()` / `runAll()` call fails with "the project index is not available".
- Inside an agent's shell the resident worker was itself started with a config of that shape:
  its path is on the parent process's command line
  (`tr '\0' '\n' < /proc/$PPID/cmdline | sed -n '/^-c$/{n;p;}'`). Passing that value to `-c`
  and `--db-password "$(cat ~/.akiba/db_password)"` is enough.

A journal `run.jsonl` is written **beside the script**: one JSON line per verb with `kind`,
`ms`, `status`, `value` or `error`, and `args`.

## How a plan executes

There is no build phase and no staged plan object: the script **is** the execution order. Every
verb runs immediately and returns an `Outcome` — the script can inspect a failure, skip it, or
call `.expect()` to turn it into an exception. Verbs are called bare: the script is compiled with
`PlanScope` as its implicit receiver (and `org.iotsplab.akiba.plan.*` imported), so it is
`programs(...)`, not `plan.programs(...)`.

```kotlin
val all = binaries("arch LIKE 'ARM%'").expect()           // Outcome<List<BinaryHandle>>
val runs = runAll(programs(), ModuleSpec("org.example.Scan")).expect()
val failed = runs.filterValues { it.statusName != "SUCCESS" }
println("failed: ${failed.size}")
```

`Outcome` methods: `expect()` (value or throw), `getOrNull()`, `map {}`, `onFailure {}`,
`recover {}`. Common failures: `ProjectExistsException`, `ProjectMissingException`,
`BinaryExistsException`, `BinaryQueryException`, `ProgramMissingException`, `PlanQueryException`.

## Projects

| Verb | Result |
|---|---|
| `createProject(name, overwrite = false)` | `Outcome<ProjectRef>`; fails if the name is taken and `overwrite` is false |
| `createOrOpenProject(name)` | `Outcome<ProjectRef>` — existing project is opened, missing one is created |
| `openProject(name)` | `Outcome<ProjectRef>` — fails when missing |

`ProjectRef` is a name plus `operator div`: `project / "raw"` is an `ImportTarget(project, "raw")`
for a subfolder; `ImportTarget(project, null)` / the bare `ProjectRef` means the project root.

## Programs

| Verb | Result |
|---|---|
| `programs(filter = "")` | `Outcome<List<ProgramHandle>>` — programs in the project index |
| `createPrograms(binaries, target)` | `Outcome<Int>` — programs created (or already present) in the target folder |
| `importAll(programs, target)` | `Outcome<Int>` — copies existing programs into the target folder |

`ProgramHandle`: `id`, `name`, `arch`, `sizeBytes`, `path`, `project`, `binaryId`.
`id` is the program identity; a program the index has never opened has no identity yet and its
`path` is used as its key in `runAll`'s result map.

`target` is a `ProjectRef` (root) or an `ImportTarget`.

### `createPrograms(binaries, target)`

Reads each binary's stored copy into the target project as one program:

- named `<binaryId>-<fileName>` so two directories with the same file name do not collide;
- binaries with no language on record are read as `Raw Binary` at `DATA:LE:64:default`
  (anything else fails with "No load spec found"); a binary whose recorded language/format and
  auto-detection both fail is retried once as raw data;
- a program whose name is already in the folder is counted and left alone — running the script
  again resumes instead of rebuilding;
- the project is opened once for the whole batch and the project index is rebuilt once at the
  end. Failures are reported per binary on stdout (`createPrograms: N/M`) and do not stop the
  batch.

## Binaries

| Verb | Result |
|---|---|
| `binaries(filter = "")` | `Outcome<List<BinaryHandle>>` — rows of the `binaries` table |
| `importBinary(path)` | `Outcome<BinaryHandle>`; a duplicate checksum raises `BinaryExistsException` |
| `importBinaries(paths)` | `Outcome<List<BinaryHandle>>` — stops at the first file that fails |

`BinaryHandle`: `id`, `path`, `sizeBytes`, `checksum`, `arch`, `format`.

Registering a binary means copying the file into the store and giving it an id; it does not
create a Ghidra program (`createPrograms` does that).

## Running modules

| Verb | Result |
|---|---|
| `runAll(programs, spec)` | `Outcome<Map<programId, ModuleRun>>` — one spec for every program |
| `runAll(programs, specFor)` | the same, with `specFor: (ProgramHandle) -> ModuleSpec` |
| `saveResult(spec, run)` | `Outcome<Boolean>` — stores the run's `result` in the module's table against its binary |

```kotlin
val spec = ModuleSpec("org.iotsplab.akiba.process.ZeroTrimmer")
    .withTimeout(600)                     // seconds; null or <= 0 means no limit
    .withConfig(mapOf("minRun" to 0x10000))
    .writable()                           // open for writing; the program is saved after the run
val runs = runAll(programs("project_dir LIKE '%/my_project'"), spec).expect()
```

`ModuleSpec(className, timeoutSeconds = null, config = null, writable = false)`. `config` is a
plain map: the runtime turns it into the module's declared config class. A module may run once
at a time per target; a concurrent run is refused.

A batch **does not stop at a failing program**: one that cannot be opened, or whose module throws
or times out, gets a `ModuleRun` with `statusName = "FAILED"` (or the module's own exit name)
and `result = mapOf("error" to message)`; the exception's stack goes to the log. With `writable`,
the program is saved only when the module actually changed it.

`ModuleRun`: `result: Map<String, Any?>?`, `status: Int`, `statusName: String`,
`durationMs: Long`, `programId: String`, `binaryId: Long?`, `columns: Map<String, String>`,
`isSuccess`.

Module results: keys must be columns the module declared (`@WithTableColumn`). `saveResult`
returns `false` when the module returned nothing or the program has no `binaryId`.

## Filters

Both query filters are **bare SQL conditions** spliced into a `WHERE` clause; an empty filter
matches everything.

- `programs(filter)` reads `project_entries`: `project_dir` (absolute project directory, e.g.
  `/home/akiba/akiba_framework/ghidra_projects/my_project`), `path`, `name`, `folder`, `size`,
  `updated_at`, `program_id`, `binary_id`.
  Example: `project_dir LIKE '%/my_project' AND name LIKE '703-%'`.
- `binaries(filter)` reads `binaries`: `id`, `original_path`, `size`, `format`, `arch`,
  `checksum`, …
  Example: `arch = 'DATA:LE:64:default'`.

Do not put user input (or `%` that is meant literally) into the filter unsanitised: it is SQL.
