#!/usr/bin/env bash
# Corre Gradle sobre clients/kmp con la salida en vivo y sin las advertencias repetidas de KMP/AGP/Skiko.
# Uso (desde git-bash): scripts/desktop/gradle.sh :desktopHost:run -Pfps
# Ojo: cmd.exe rompe argumentos con espacios o ';' (pasa guiones por archivo, no por -P).
cd "$(dirname "$0")/../.." || exit 1
./gradlew.bat -p clients/kmp "$@" --no-configuration-cache --console=plain 2>&1 | grep --line-buffered -v -E \
  "^> Task .*(UP-TO-DATE|NO-SOURCE|SKIPPED)$|kmpPartiallyResolved|^\s*$|WARNING: The 'commonTest'|android\.sync\.suppressAgpWarnings|Skiko (is|dependencies)|coil-core|^w: |^\s+\\\\---|This may lead|Such version|You can inspect|See more details|^Note:|Please align|^> Configure project|Task '.*' for target|^Reason:|^Solution|Default Kotlin Hierarchy|Explicit \.dependsOn|^\[androidMain|Consider removing|'kotlin\.mpp|to your gradle|^Learn more|[Cc]interop|cross compilation|cannot be built on this machine|^iosArm64|Remove the cinterop|Build on a compatible|To disable klib|To hide this|^\s+\* |checkDesktopMainComposeLibrariesCompatibility|Problems report|Deprecated Gradle features|warning-mode all|command_line_warnings"
exit "${PIPESTATUS[0]}"
