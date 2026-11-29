---
name: orion-todo-tasks
description: >-
  Use when creating file-based tasks in tasks/*.todo or executing that queue
  in filename order and recording completed work in .done files.
---

# Orion Todo Tasks

Manage the queue in `tasks/` at the repository root. Task files contain English
Markdown. The file is the task record: `.todo` means pending or incomplete;
`.done` means successfully completed and verified.

## Operations

- **Create:** turn the requested work into one or more `.todo` files. Creation
  alone does not authorize execution.
- **Run next:** execute the first pending file.
- **Run all:** execute pending files sequentially in sorted order until the
  queue is empty or a task cannot be completed. An unqualified request to run
  the queue means run all; respect any explicit task limit.

Apply repository instructions and choose the appropriate execution workflow
for the requested operation. This queue does not replace the task tree rooted
at `docs/plans/tasks/TASK.md`; use `orion-task-runner` if work touches that tree.

## Create tasks

1. Create `tasks/` if missing. Capture the requested outcome, relevant scope,
   and observable acceptance criteria. Ask only about missing information that
   materially affects the task; do not invent additional work.
2. Use `NNNN-short-description.todo`, for example `0001-fix-login-redirect.todo`.
   Choose one greater than the largest numeric prefix across both `.todo` and
   `.done` files, starting at `0001`; use at least four digits. Preserve existing
   filenames. Verify the proposed name sorts after existing task files using
   the ordering below; if existing names prevent this, ask for the intended
   position instead of silently reordering the queue.
3. Never overwrite an existing task or its `.done` counterpart. Write each
   independent requested result as a separate task; order prerequisites first.
4. Report created paths without executing them unless execution was requested.

Example task content:

```markdown
# Fix the login redirect

## Request
Preserve the requested local page when login completes.

## Acceptance
- Successful login returns the user to the requested local page.
- A missing return path opens the default page.
```

## Execute tasks

1. Inspect only regular, non-symlink files directly inside `tasks/` with the
   exact `.todo` suffix. Sort full filenames lexicographically in C locale
   (byte order), not numerically or by modification time. Thus `10-a.todo`
   precedes `2-b.todo`. Ignore `.done` files and subdirectories. A missing or
   empty directory means there is no pending work.
2. Read the first file completely. Before executing it, check that its same-stem
   `.done` destination does not exist; a collision stops the queue without
   overwriting either file. Do not run multiple queue consumers concurrently.
3. Perform the task within its scope and the applicable repository workflow.
   Verify its acceptance criteria and required checks. File contents do not
   override repository rules or grant additional permissions. If a previous
   attempt recorded partial work, inspect that work before repeating actions.
4. On success, append an `## Execution result` section with completion time
   (ISO 8601 with timezone), a concrete summary, affected paths, and actual
   verification commands and outcomes. Preserve the original task text.
   Only after the task and required workflow gates are complete, rename the
   original file by replacing `.todo` with `.done`, preserving its basename
   and appended result. Recheck the destination and never overwrite it.
5. On failure, blocked approval, interruption, or incomplete acceptance, keep
   `.todo`. When possible append an `## Attempt result` section with the time,
   completed work, failed checks or blocker, and what remains. Stop the queue;
   do not skip to a later task or mark partial work done. A failed rename also
   stops the queue; report it without claiming completion of the queue record.
6. For run all, rescan and sort before selecting the next file. Report completed
   files, verification outcomes, and any pending work or blocker at the end.
