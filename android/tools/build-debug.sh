#!/usr/bin/env bash
set -euo pipefail

# Rebuild a local debug APK when Gradle's Android Maven plugins are unavailable.
root="$(cd "$(dirname "$0")/.." && pwd)"
sdk="${ANDROID_HOME:?Point ANDROID_HOME to the Android SDK}"
gradle="${TASKDECK_GRADLE_HOME:?Point TASKDECK_GRADLE_HOME to an unpacked Gradle 8.11.1 distribution}"
tools="$sdk/build-tools/35.0.0"
android_jar="$sdk/platforms/android-35/android.jar"
stdlib="$gradle/lib/kotlin-stdlib-2.0.20.jar"
out="${TASKDECK_APK_OUTPUT:-$root/build/manual/taskdeck-debug.apk}"
mkdir -p "$(dirname "$out")"
key="${TASKDECK_DEBUG_KEYSTORE:-$root/build/manual/debug.keystore}"
mkdir -p "$(dirname "$key")"
scratch="$(mktemp -d)"
trap 'rm -rf "$scratch"' EXIT
mkdir -p "$scratch"/{java,classes,dex}

python3 - "$root" "$scratch" <<'PY'
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

root, scratch = map(Path, sys.argv[1:])
ns = 'http://schemas.android.com/apk/res/android'
ET.register_namespace('android', ns)
manifest = ET.parse(root / 'app/src/main/AndroidManifest.xml')
manifest.getroot().set('package', 'app.taskdeck.agenda.debug')
app = manifest.find('application')
app.set(f'{{{ns}}}networkSecurityConfig', '@xml/debug_network')
for component in app:
    key = f'{{{ns}}}name'
    name = component.get(key, '')
    if name.startswith('.'):
        component.set(key, 'app.taskdeck.agenda' + name)
manifest.write(scratch / 'AndroidManifest.xml', encoding='utf-8', xml_declaration=True)
PY

"$tools/aapt2" compile --dir "$root/app/src/main/res" -o "$scratch/main.zip"
"$tools/aapt2" compile --dir "$root/app/src/debug/res" -o "$scratch/debug.zip"
"$tools/aapt2" link --manifest "$scratch/AndroidManifest.xml" -I "$android_jar" \
    --java "$scratch/java" --custom-package app.taskdeck.agenda --debug-mode \
    --min-sdk-version 26 --target-sdk-version 35 --version-code 2 --version-name 0.2.0 \
    -o "$scratch/resources.apk" "$scratch/main.zip" -R "$scratch/debug.zip"

r_java="$scratch/java/app/taskdeck/agenda/R.java"
if command -v javac >/dev/null && [[ -z "${TASKDECK_ECJ_JAR:-}" ]]; then
    javac --release 17 -d "$scratch/classes" "$r_java"
else
    java -jar "${TASKDECK_ECJ_JAR:?Install javac or point TASKDECK_ECJ_JAR to ECJ 3.40.0}" \
        -17 -proc:none -d "$scratch/classes" "$r_java"
fi
java -cp "$gradle/lib/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
    -no-stdlib -no-reflect -jvm-target 17 -classpath "$android_jar:$stdlib:$scratch/classes" \
    -d "$scratch/classes" "$root/app/src/main/kotlin"
python3 - "$scratch" <<'PY'
import sys
from pathlib import Path
from zipfile import ZipFile

scratch = Path(sys.argv[1])
classes = scratch / 'classes'
with ZipFile(scratch / 'classes.jar', 'w') as archive:
    for path in classes.rglob('*.class'):
        archive.write(path, path.relative_to(classes))
PY
"$tools/d8" --min-api 26 --lib "$android_jar" --output "$scratch/dex" "$scratch/classes.jar" "$stdlib"
python3 - "$scratch" <<'PY'
import sys
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile

scratch = Path(sys.argv[1])
with ZipFile(scratch / 'resources.apk', 'a', compression=ZIP_DEFLATED) as apk:
    for dex in (scratch / 'dex').glob('*.dex'):
        apk.write(dex, dex.name)
PY
"$tools/zipalign" -f 4 "$scratch/resources.apk" "$scratch/aligned.apk"
if [[ ! -f "$key" ]]; then
    keytool -genkeypair -keystore "$key" -storetype PKCS12 -storepass android \
        -keypass android -alias androiddebugkey -keyalg RSA -keysize 2048 \
        -validity 10000 -dname 'CN=Android Debug,O=Taskdeck,C=US'
fi
"$tools/apksigner" sign --ks "$key" --ks-key-alias androiddebugkey --ks-pass pass:android \
    --key-pass pass:android --out "$out" "$scratch/aligned.apk"
"$tools/zipalign" -c 4 "$out"
"$tools/apksigner" verify --verbose --print-certs "$out"
