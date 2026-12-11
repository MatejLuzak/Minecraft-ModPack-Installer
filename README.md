# Minecraft ModPack Installer

A reusable Java installer for Minecraft modpacks. It reads a pack manifest and files from `modpack_assets.zip` beside the installer JAR.

## Use

1. Install Java 17 or newer and launch the Minecraft profile for your pack's required loader and version at least once.
2. Keep the installer JAR and `modpack_assets.zip` in the same folder.
3. Run `java -jar Minecraft-ModPack-Installer.jar`, using the actual JAR filename. The installer detects the game folder. For a separate instance, pass `--game-dir "<instance game folder>"`.

The installer supports loader detection for Fabric, Quilt, Forge, and NeoForge. The assets builder currently reads Fabric-format mod metadata. The pack manifest controls available options and version requirements.

## Build

Use Python 3.11 or newer, a JDK 17 or newer, and Gson 2.14.0. The output JAR includes Gson.

```sh
python build.py installer --javac javac --gson gson-2.14.0.jar --version 2.0.16 --output Minecraft-ModPack-Installer.jar
```

Run `python build.py assets --help` for the assets builder. Pass a pack manifest, loader profile JSON, required input directory, and optional input directory. The builder writes a single ZIP with loose assets and the generated manifest.

The manifest can list allowed shader dependency versions in `shaderVersions` and per-mod restrictions in `modCompatibility`. An optional `keybind-options.txt` provides Minecraft `key_` entries, and `resource-pack-options.txt` specifies the resource-pack selection and order.
