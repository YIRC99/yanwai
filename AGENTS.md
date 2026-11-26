# Local development rules

- 功能入口默认只展示名称和图标。只在用户需要了解当前状态、数据用途或下一步操作时补充小字，避免在功能名称下面重复介绍用途。

- Work in the current checkout. Do not use worktrees. Preserve unrelated changes.
- Every local commit must advance both `versionName` and `versionCode` in `version.properties`, including follow-up fixes. Use `powershell -File tools/bump-version.ps1` for a patch, or `-Part minor` for a feature batch.
- `version.properties` is the single version source. The Gradle package, app header next to 言外, analysis cards and diagnostics must use generated `BuildConfig` values, never independently hard-coded version strings.
- Stage the version update with its corresponding changes. Enable the tracked guard with `git config core.hooksPath .githooks`; it checks the staged version against HEAD. Do not bypass the guard to commit an unchanged version.
- Validate code changes with the relevant offline tests and a Debug build. Use `--no-daemon -Pkotlin.compiler.execution.strategy=in-process`; leave device UI testing to the user unless explicitly requested.
- 每次开发完成并通过验证后，检查 ADB 手机连接，使用与手机现有言外一致的签名覆盖安装本次 APK，并核对设备上的 versionName 和 versionCode。
- For a long implementation task, make a scoped local commit before finishing. Do not push or publish unless asked. Check that no project server or compilation process was left running.
