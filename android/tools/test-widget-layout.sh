#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
gradle="${TASKDECK_GRADLE_HOME:?Point TASKDECK_GRADLE_HOME to an unpacked Gradle 8.11.1 distribution}"
stdlib="$gradle/lib/kotlin-stdlib-2.0.20.jar"
scratch="$(mktemp -d)"
trap 'rm -rf "$scratch"' EXIT
java -cp "$gradle/lib/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
    -no-stdlib -no-reflect -jvm-target 17 -classpath "$stdlib" -d "$scratch" \
    "$root/app/src/main/kotlin/app/taskdeck/agenda/WidgetLayout.kt" "$root/tools/tests/WidgetLayoutCheck.kt"
java -cp "$scratch:$stdlib" app.taskdeck.agenda.WidgetLayoutCheckKt \
    "$root/app/src/main/res/values/docket_widget_dimensions.xml"
