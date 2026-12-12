# Branches in this fork

Read CLAUDE.md for the project itself. This file is only about how the branches work.

- `origin` is upstream, `macedonga/visor`. `fork` is this fork, `skorokithakis/visor`.
- `personal` holds all of my latest work, and it is the build I use on my phone. It is upstream `main`
  with every one of my branches merged in.
- Each change goes on its own branch from upstream `main`, named for the change (for example
  `fix/wake-word-headset-route`). That branch is what goes upstream as a pull request, so it holds only
  that change.
- After a change is committed on its branch, merge the branch into `personal` and push both, so
  `personal` never falls behind. When a branch gets new commits, merge it into `personal` again.
- When upstream `main` moves, merge it into `personal` too.
- This file stays on `personal` only. Never put it, or anything else that is only for this fork, on a
  branch that goes upstream.
- Merge into `personal`; do not rebase it or force push it.
