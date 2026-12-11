"""Build the client-only title screen label for a Triton pack release."""

import argparse
import json
import os
from pathlib import Path
import subprocess
import tempfile
import zipfile


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("manifest", "game-dir", "javac", "output"):
        parser.add_argument("--" + name, required=True, type=Path)
    args = parser.parse_args()
    pack = json.loads(args.manifest.read_text(encoding="utf-8"))
    game_version = pack["minecraftVersion"]
    loader_version = pack["modLoaderVersion"]
    libraries = args.game_dir / "libraries"
    classpath = [
        args.game_dir / "versions" / game_version / (game_version + ".jar"),
        libraries / "net/fabricmc/fabric-loader" / loader_version / f"fabric-loader-{loader_version}.jar",
        *libraries.glob("com/mojang/brigadier/*/*.jar"),
        *libraries.glob("com/mojang/datafixerupper/*/*.jar"),
    ]
    fabric_api, = (args.game_dir / "mods").glob(f"fabric-api-*+{game_version}.jar")
    metadata = {
        "schemaVersion": 1,
        "id": "triton_pack_label",
        "name": "Triton Pack Label",
        "version": pack["version"],
        "environment": "client",
        "entrypoints": {"client": ["triton.packlabel.PackLabel"]},
        "depends": {
            "minecraft": game_version,
            "fabricloader": ">=" + loader_version,
            "fabric-screen-api-v1": "*",
        },
    }

    with tempfile.TemporaryDirectory() as temp:
        work = Path(temp)
        with zipfile.ZipFile(fabric_api) as api:
            for module in ("fabric-api-base", "fabric-screen-api-v1"):
                name, = (n for n in api.namelist() if n.startswith(f"META-INF/jars/{module}-"))
                classpath.append(Path(api.extract(name, work)))
        release = work / "PackRelease.java"
        constants = "\n".join(
            f"    static final String {key.upper()} = {json.dumps(pack[key], ensure_ascii=False)};"
            for key in ("id", "name", "version")
        )
        release.write_text(
            f"package triton.packlabel;\n\nfinal class PackRelease {{\n{constants}\n}}\n",
            encoding="utf-8",
        )
        classes = work / "classes"
        subprocess.run(
            [args.javac, "--release", "25", "-encoding", "UTF-8", "-classpath",
             os.pathsep.join(map(str, classpath)), "-d", classes,
             Path(__file__).with_name("PackLabel.java"), release],
            check=True,
        )
        with zipfile.ZipFile(args.output, "x", zipfile.ZIP_DEFLATED) as jar:
            jar.writestr("fabric.mod.json", json.dumps(metadata, indent=2) + "\n")
            for path in sorted(classes.rglob("*.class")):
                jar.write(path, path.relative_to(classes).as_posix())


if __name__ == "__main__":
    main()
