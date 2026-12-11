"""Build reusable installer code or a versioned Fabric modpack assets ZIP."""

import argparse
from contextlib import contextmanager
import io
import json
import pathlib
import re
import shutil
import subprocess
import tempfile
import zipfile


@contextmanager
def asset_source(path):
    if path.is_dir():
        files = {file.relative_to(path).as_posix(): file for file in path.rglob("*") if file.is_file()}

        def open_file(name):
            return files[name].open("rb")

        yield list(files), open_file
    else:
        with zipfile.ZipFile(path) as archive:
            if archive.testzip():
                raise ValueError(f"Corrupt pack archive: {path}")
            yield [entry.filename for entry in archive.infolist() if not entry.is_dir()], archive.open


def mod_info(data, path, libraries):
    with zipfile.ZipFile(io.BytesIO(data)) as jar:
        meta = json.loads(jar.read("fabric.mod.json"), strict=False)
        info = {
            "id": meta["id"],
            "name": meta.get("name", meta["id"]),
            "version": meta["version"],
            "path": path,
        }
        for nested in meta.get("jars", []):
            name = nested["file"]
            dependency = mod_info(jar.read(name), name, libraries)
            libraries[(dependency["id"], dependency["version"])] = dependency
    return info


def build_assets(args):
    manifest = json.loads(args.manifest.read_text(encoding="utf-8"))
    loader = json.loads(args.loader_profile.read_text(encoding="utf-8"))
    if manifest["loaderProfile"] != loader["id"] or manifest["minecraftVersion"] != loader["inheritsFrom"]:
        raise ValueError("The manifest and Fabric launcher metadata do not match.")
    loader_type = re.sub("[^a-z]", "", manifest["modLoader"].lower())
    artifacts = {
        "fabric": "net.fabricmc:fabric-loader",
        "quilt": "org.quiltmc:quilt-loader",
        "neoforge": "net.neoforged:neoforge",
        "forge": "net.minecraftforge:forge",
    }
    key = next((name for name in artifacts if name in loader_type), None)
    versions = {manifest["modLoaderVersion"]}
    if key == "forge":
        versions.add(manifest["minecraftVersion"] + "-" + manifest["modLoaderVersion"])
    expected_coordinates = {artifacts[key] + ":" + version for version in versions} if key else set()
    if not any(":".join(lib["name"].split(":")[:3]) in expected_coordinates for lib in loader["libraries"]):
        raise ValueError("The manifest and launcher profile loader versions differ.")

    libraries = {}
    manifest.update(formatVersion=2, loaderMetadata="loader-profile.json")
    seen = {"modpack.json", "loader-profile.json"}
    for path, group, file_group in [
        (args.base, "requiredMods", "requiredFiles"),
        (args.optional, "optionalMods", "optionalFiles"),
    ]:
        manifest[group] = []
        manifest[file_group] = []
        if path is None:
            continue
        with asset_source(path) as (names, open_file):
            if group == "optionalMods":
                expected = set().union(*(manifest[key] for key in ("shaderFiles", "resourceFiles", "sharedVisualFiles")))
                if missing := expected.difference(names):
                    raise ValueError(f"Optional file rules refer to missing files: {sorted(missing)}")
            for name in sorted(names):
                relative = pathlib.PurePosixPath(name)
                if (relative.is_absolute() or "\\" in name or ":" in name or ".." in relative.parts
                        or relative.as_posix() != name or name.casefold() in seen):
                    raise ValueError(f"Unsafe or duplicate asset path: {name}")
                seen.add(name.casefold())
                if (name.startswith(("mods/", "config/", "resourcepacks/", "shaderpacks/"))
                        or name in {"diorama/config.json", "resource-pack-options.txt", "keybind-options.txt"}):
                    manifest[file_group].append(name)
                if name.startswith("mods/") and name.endswith(".jar"):
                    with open_file(name) as mod:
                        manifest[group].append(mod_info(mod.read(), name, libraries))
    manifest["bundledDependencies"] = [libraries[key] for key in sorted(libraries)]
    with zipfile.ZipFile(args.output, "x", zipfile.ZIP_DEFLATED) as out:
        out.writestr("modpack.json", json.dumps(manifest, indent=2, ensure_ascii=False) + "\n")
        out.write(args.loader_profile, manifest["loaderMetadata"])
        for path in (args.base, args.optional):
            if path is None:
                continue
            with asset_source(path) as (names, open_file):
                for name in names:
                    with open_file(name) as src, out.open(name, "w") as dest:
                        shutil.copyfileobj(src, dest)


def build_installer(args):
    source = pathlib.Path(__file__).with_name("PackInstaller.java")
    with tempfile.TemporaryDirectory() as temp:
        classes = pathlib.Path(temp)
        subprocess.run(
            [args.javac, "--release", "17", "-cp", args.gson, "-d", classes, source],
            check=True,
        )
        with zipfile.ZipFile(args.output, "x", zipfile.ZIP_DEFLATED) as out:
            out.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\nMain-Class: PackInstaller\n"
                         f"Implementation-Version: {args.version}\n\n")
            for path in sorted(classes.glob("*.class")):
                out.write(path, path.name)
            with zipfile.ZipFile(args.gson) as library:
                for name in library.namelist():
                    if name.startswith("com/google/gson/") and not name.endswith("/"):
                        out.writestr(name, library.read(name))
                for name in library.namelist():
                    if "license" in name.lower() or "notice" in name.lower():
                        out.writestr("gson-credits/" + name, library.read(name))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    assets = commands.add_parser("assets")
    installer = commands.add_parser("installer")
    for command, names in [
        (assets, ("manifest", "base", "output")),
        (installer, ("gson", "javac", "output")),
    ]:
        for name in names:
            command.add_argument("--" + name, type=pathlib.Path, required=True)
    assets.add_argument("--optional", type=pathlib.Path)
    assets.add_argument("--loader-profile", "--fabric-profile", type=pathlib.Path, required=True)
    installer.add_argument("--version", required=True, help="Version of the reusable installer code")
    args = parser.parse_args()
    (build_assets if args.command == "assets" else build_installer)(args)
    with zipfile.ZipFile(args.output) as result:
        if bad := result.testzip():
            raise ValueError(f"Archive failed verification: {bad}")


if __name__ == "__main__":
    main()
