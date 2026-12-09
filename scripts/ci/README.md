# Pending CI change for 3.9.2

`3.9.2-build-apk-workflow.patch` must be applied to `.github/workflows/build-apk.yml`
before 3.9.2 is merged to `main` (the token that pushed `wip-3.9.2` has no `workflow`
scope, so the change could not be pushed as a workflow edit):

- Psiphon is a library inside `libfastcore.so`: fetch only `tor xray`, and stop
  requiring `libpsiphon.so` in the APK check (it is no longer shipped), in the
  build, smoke and android-smoke jobs.
- `FASTVPN_UPDATE_PUBKEY` (a repository *variable*, the public half of the update
  key) is passed to `scripts/build-core.sh`, which embeds it so the core can check
  the signed `public-subs.json`. Unset, the app keeps its built-in list.

Apply with `git apply scripts/ci/3.9.2-build-apk-workflow.patch`, then delete this folder.
