# Minecraft ModPack Installer

A reusable Java installer for Minecraft modpacks. It reads a pack manifest and files from `modpack_assets.zip` beside the installer JAR.

## Use

1. Install Java 17 or newer and launch the Minecraft profile for your pack's required loader and version at least once.
2. Keep the installer JAR and `modpack_assets.zip` in the same folder.
3. Run `java -jar Minecraft-ModPack-Installer.jar`, using the actual JAR filename. The installer detects the game folder. For a separate instance, pass `--game-dir "<instance game folder>"`.

The installer supports loader detection for Fabric, Quilt, Forge, and NeoForge. The assets builder currently reads Fabric-format mod metadata. The pack manifest controls available options and version requirements.

## Prism Launcher

The installer checks Prism's standard Windows, macOS, Linux and Linux Flatpak locations. It reads the configured instance directory and compares the Minecraft and loader versions in each instance's `mmc-pack.json` with the pack requirements. The component versions take priority over old launch logs.

If multiple targets exist, choose the installation to manage and check the displayed game path. An existing installation of this pack is preferred, with matching Prism instances first. Updates and removal use the selected folder's own installation record. The installer does not create Prism instances or change launcher profiles.

For portable setups, use `--game-dir` with the instance's inner `minecraft` or `.minecraft` directory. Run `java -jar Minecraft-ModPack-Installer.jar --detect` to print the default target without installing anything.

## Build

Use Python 3.11 or newer, a JDK 17 or newer, and Gson 2.14.0. The output JAR includes Gson.

```sh
python build.py installer --javac javac --gson gson-2.14.0.jar --version 2.1.0 --output Minecraft-ModPack-Installer.jar
```

Run `python build.py assets --help` for the assets builder. Pass a pack manifest, loader profile JSON, required input directory, and optional input directory. The builder writes a single ZIP with loose assets and the generated manifest.

The installer checks the required loader and game version. Shader selection is available whenever the pack includes shaders. An optional `keybind-options.txt` provides Minecraft `key_` entries, and `resource-pack-options.txt` specifies the resource-pack selection and order.

## Structure of modpack_assets.zip

Put these files at the ZIP root. Use forward slashes in paths and include each path only once, including across the required and optional inputs. The installer expects loose mod JARs, configs, resource-pack ZIPs, and shader-pack ZIPs in their respective folders. Avoid wrapping the files in an extra folder or ZIP.

```text
modpack_assets.zip
├── modpack.json
├── loader-profile.json
├── mods/
│   └── example-mod.jar
├── config/
│   └── example-mod.json
├── resourcepacks/
│   └── Example Resources.zip
├── shaderpacks/
│   ├── Example Shaders.zip
│   └── Example Shaders.zip.txt
├── resource-pack-options.txt
└── keybind-options.txt
```

Only the two metadata files are always needed. Add the other entries when your pack uses them. The optional `resource-pack-options.txt` and `keybind-options.txt` are presets that the installer applies to `options.txt` when their corresponding boxes are checked. Do not include an entire `options.txt`. A resource-pack preset uses Minecraft's saved order, from lower to higher priority.

```text
resourcePacks:["vanilla","file/Example Resources.zip"]
incompatibleResourcePacks:[]
```

A keybind preset contains only Minecraft's `key_` entries, one per line.

```text
key_key.forward:key.keyboard.w
key_key.attack:key.mouse.left
```

## Creating modpack.json

Copy `pack-manifest.example.json` to `pack-manifest.json` and customize it for your pack. Set the Minecraft and loader versions to match your target instance. The loader profile JSON passed to the builder must have the same `id`, inherit the specified Minecraft version, and list the matching loader library.

```json
{
  "id": "example-pack",
  "name": "Example Pack",
  "version": "1.0.0",
  "installerTitle": "Example Pack Installer",
  "minecraftVersion": "26.3",
  "modLoader": "Fabric Loader",
  "modLoaderVersion": "0.20.1",
  "loaderProfile": "fabric-loader-0.20.1-26.3",
  "shaderFiles": [],
  "resourceFiles": [],
  "sharedVisualFiles": []
}
```

| Field | How to use it |
| --- | --- |
| `id` | Stable lowercase identifier using letters, digits, hyphens, and underscores. Keep it across upgrades so the installer can find its previous records. |
| `name`, `installerTitle` | The pack's display name and the installer window title. |
| `version` | Three numeric components. Increase the version when releasing updated assets. |
| `minecraftVersion`, `modLoader`, `modLoaderVersion`, `loaderProfile` | Target game version, loader name, loader version, and exact loader profile ID. |
| `shaderFiles`, `resourceFiles`, `sharedVisualFiles` | Exact paths from the optional input, such as `config/iris.properties`. These associate extra files with shader, resource-pack, or shared visual options. Use empty arrays for unused groups. |

Stage the mandatory files in `required/` and optional files in `optional/`, using the corresponding ZIP-relative paths inside each directory. The builder combines the directories without preserving the staging directory names.

```sh
python build.py assets --manifest pack-manifest.json --loader-profile loader-profile.json --base required --optional optional --output modpack_assets.zip
```

The builder writes the final `modpack.json` into the ZIP. It adds `formatVersion` (currently `2`), `loaderMetadata` (the path to the loader profile), `requiredFiles`, `optionalFiles`, `requiredMods`, `optionalMods`, and `bundledDependencies`. File lists contain ZIP-relative paths. The two mod lists are generated from each JAR's Fabric metadata and contain its `id`, `name`, `version`, and `path`. Update the input manifest and rebuild whenever the files or settings change.

## Optional title-screen label

`PackLabel.java` and `build_label.py` build the Fabric client mod that displays the pack name and version on the Minecraft title screen. Pass your own pack manifest to the label builder. Use `python build_label.py --help` for the required inputs. The build uses the Minecraft and Fabric API files from a local game directory. Put the generated mod JAR under `mods/` in the required input directory when building the assets ZIP.
