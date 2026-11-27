"""Compile Mask DevTools and package it as a MargyT plugin."""

import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
from zipfile import ZIP_DEFLATED, ZipFile

ROOT = Path(__file__).resolve().parent


def compile_java(source_dir, classpath, output):
    sources = sorted(source_dir.rglob("*.java"))
    subprocess.run(
        ["javac", "--release", "17", "-proc:none", "-encoding", "UTF-8",
         "-classpath", os.pathsep.join(map(str, classpath)), "-d", str(output),
         *map(str, sources)],
        check=True,
    )


def main():
    sdk_root = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if not sdk_root:
        raise SystemExit("Set ANDROID_HOME to the Android SDK directory.")

    sdk = Path(sdk_root).resolve()
    android_jar = sdk / "platforms" / "android-35" / "android.jar"
    d8_name = "d8.bat" if os.name == "nt" else "d8"
    d8 = sdk / "build-tools" / "35.0.0" / d8_name
    if not android_jar.is_file() or not d8.is_file():
        raise SystemExit('Install SDK packages "platforms;android-35" and "build-tools;35.0.0".')

    dist = ROOT / "dist"
    dist.mkdir(exist_ok=True)
    output = dist / "mask-devtools.mtp"
    with TemporaryDirectory(prefix=".build-", dir=dist) as temp:
        work = Path(temp)
        api = work / "api"
        classes = work / "classes"
        dex = work / "dex"
        dex.mkdir()
        compile_java(ROOT / "compile-api", [android_jar], api)
        compile_java(ROOT / "java", [android_jar, api], classes)
        subprocess.run(
            [str(d8), "--release", "--min-api", "23", "--lib", str(android_jar),
             "--classpath", str(api), "--output", str(dex),
             *map(str, sorted(classes.rglob("*.class")))],
            check=True,
        )

        package = work / output.name
        with ZipFile(package, "w", ZIP_DEFLATED) as plugin:
            plugin.write(ROOT / "manifest.json", "manifest.json")
            plugin.write(dex / "classes.dex", "classes.dex")
        package.replace(output)

    print(output.relative_to(ROOT))


if __name__ == "__main__":
    main()
