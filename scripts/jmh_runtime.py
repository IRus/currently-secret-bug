"""Use one JMH harness for local variants and historical mutex classes."""
from io import BytesIO
from shutil import copy, copytree
import subprocess
from zipfile import ZipFile

before_shrink = "13086de0ea18ba20c009eae9aebb761d50790198"
gradle = ["sh", "gradlew", "--no-daemon", "--no-watch-fs",
          "-Pkotlin.compiler.execution.strategy=in-process", "--console=plain", "-q"]


def harness():
    return subprocess.check_output([*gradle, "queueRuntime"], text=True).strip().splitlines()[-2:]


def compile_mutex(cp, directory, revision=None, change=None):
    directory = directory.resolve()
    config = ("build.gradle.kts", "settings.gradle.kts", "gradle.properties")
    if revision:
        archive = subprocess.check_output(["git", "archive", "--format=zip", revision, *config, "src/main"])
        with ZipFile(BytesIO(archive)) as files:
            files.extractall(directory)
    else:
        copytree("src/main", directory / "src/main", dirs_exist_ok=True)
        for file in config:
            copy(file, directory)
    if change:
        pattern, replacement = change
        file = directory / "src/main/kotlin/StripedVertexMutex.kt"
        code = file.read_text()
        if code.count(pattern) != 1:
            raise ValueError(f"Expected {pattern} in {file}")
        file.write_text(code.replace(pattern, replacement))
    subprocess.run([*gradle, "-p", directory, "classes"], check=True)
    classes = directory / "build/classes/kotlin/main"
    if not (classes / "StripedVertexMutex.class").is_file():
        raise ValueError(f"No Striped in {classes}")
    return f"{classes}:{cp}"
