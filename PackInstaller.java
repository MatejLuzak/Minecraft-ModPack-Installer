import com.google.gson.*;
import java.awt.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.List;
import java.util.regex.Pattern;
import java.util.zip.*;
import javax.swing.*;

public final class PackInstaller {
    private static final Gson JSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Color NAVY = new Color(0x102C43);
    private static final Color AQUA = new Color(0x126C79);
    private static final Color SURFACE = new Color(0xEFF5F8);
    private static final Color INK = new Color(0x18354B);
    private static final Color MUTED = new Color(0x4C6475);
    private static final Color BORDER = new Color(0xD6E4EA);
    private static final Color GREEN = new Color(0x167044);
    private static final Color RED = new Color(0xB91C1C);
    private static final Color YELLOW = new Color(0x946200);
    private static PackSpec PACK;
    private static Path assets;
    private static String STATE;
    private static String VERSION_FILE;
    private static OptionalContent optionalContent;
    record PackSpec(String id, String name, String version, String loaderProfile, String installerTitle,
                    String modLoader, String modLoaderVersion, String minecraftVersion,
                    Set<String> shaderFiles, Set<String> resourceFiles, Set<String> sharedVisualFiles,
                    Set<String> shaderRequirements, int formatVersion, String baseArchive, String optionalArchive,
                    String loaderMetadata, List<PackMod> requiredMods, List<PackMod> optionalMods,
                    List<PackMod> bundledDependencies, List<String> requiredFiles, List<String> optionalFiles) {}
    record OptionalContent(boolean resources, boolean shaders) {}
    record PackMod(String id, String name, String version, String path) {
        String title() { return name + "  \u2022  " + version; }
    }
    record Choices(boolean extras, boolean resources, boolean shaders, boolean replaceConfigs, boolean keybinds,
                   Set<String> skippedConfigs, Set<String> skippedMods) {
        Choices {
            skippedConfigs = Set.copyOf(skippedConfigs);
            skippedMods = Set.copyOf(skippedMods);
        }
    }
    record Mod(String id, String name, String version, String description, Set<String> provides, Set<String> needs, List<Mod> embedded) {}
    record Plan(Path game, String version, Choices choices, Map<String, byte[]> files,
                Map<String, String> previous, Map<String, Path> replacements, List<String> report) {}
    record Removal(Path game, Path launcher, List<String> files, Map<String, String> restores, List<String> report) {}
    record InstallationLocation(String operatingSystem, String launcherName, Path launcher, Path game) {}
    private enum LoaderEvidence { INSTALLED_FILES, LAST_LAUNCH, MISSING }
    private static final Pattern LOADER_START = Pattern.compile(
        "^\\[[^\\]]+\\] \\[main/INFO\\]: Loading Minecraft (\\S+) with (Fabric|Quilt) Loader (\\S+)(?:\\s.*)?$");
    private static final Pattern MODLAUNCHER_START = Pattern.compile(
        "^\\[[^\\]]+\\] \\[main/INFO\\](?: \\[[^\\]]+\\])?: ModLauncher running: args \\[");

    private static PackSpec loadPack() throws IOException {
        try (InputStream input = asset("modpack.json")) {
            PackSpec pack = JSON.fromJson(new InputStreamReader(input, StandardCharsets.UTF_8), PackSpec.class);
            if (pack == null || (pack.formatVersion() != 1 && pack.formatVersion() != 2)
                    || pack.name() == null || pack.name().isBlank()
                    || !pack.id().matches("[a-z0-9_-]+") || !pack.loaderProfile().matches("[a-zA-Z0-9._+-]+")
                    || !pack.version().matches("\\d+\\.\\d+\\.\\d+"))
                throw new IOException("Invalid pack manifest.");
            return pack;
        }
    }

    public static void main(String[] args) throws Exception {
        try {
            Path installer = Path.of(PackInstaller.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            assets = installer.resolveSibling("modpack_assets.zip");
            if (!Files.isRegularFile(assets))
                throw new IOException("Put modpack_assets.zip beside the installer JAR. Expected: " + assets);
            PACK = loadPack();
            STATE = "." + PACK.id() + "-pack.json";
            VERSION_FILE = PACK.id() + "-version.txt";
            optionalContent = detectOptionalContent();
        } catch (IOException | RuntimeException e) {
            if (args.length != 0 || GraphicsEnvironment.isHeadless()) throw e;
            runGui(() -> JOptionPane.showMessageDialog(null, e.getMessage(),
                "Could not open modpack assets", JOptionPane.ERROR_MESSAGE), 1);
            return;
        }
        if (args.length >= 1 && args[0].equals("--detect")) {
            InstallationLocation location = requestedLocation(Arrays.copyOfRange(args, 1, args.length));
            System.out.println("Detected OS: " + location.operatingSystem());
            System.out.println("Detected launcher: " + location.launcherName());
            System.out.println("Minecraft launcher folder: " + location.launcher());
            System.out.println("Minecraft game folder: " + location.game());
            System.out.println(installedVersionLabel(readInstalledVersion(location.game())));
            System.out.println("Available version: " + PACK.version());
            System.out.println("Pack: " + PACK.name());
            System.out.println("Resource packs: " + optionalContent.resources());
            System.out.println("Shader packs: " + optionalContent.shaders());
            System.out.println("Shader option: " + (optionalContent.shaders()
                ? "Available" : "Unavailable"));
            System.out.println("Uninstall option: " + (hasInstallRecord(location.game()) ? "Available" : "Unavailable"));
            System.out.println("Required loader: " + switch (loaderEvidence(location.game())) {
                case INSTALLED_FILES -> "Installed in game folder";
                case LAST_LAUNCH -> "Matched in last launch log";
                case MISSING -> "Missing";
            });
            return;
        }
        if (args.length == 1 && args[0].equals("--list-mods")) {
            previewMods().forEach((group, entries) -> {
                System.out.println(group);
                entries.forEach(m -> System.out.println(m.title() + "  [" + m.id() + "]"));
            });
            return;
        }
        if ((args.length == 7 || args.length == 8) && args[0].equals("--test-install")) {
            Plan plan = plan(Path.of(args[1]), new Choices(
                Boolean.parseBoolean(args[3]), Boolean.parseBoolean(args[4]), Boolean.parseBoolean(args[5]),
                Boolean.parseBoolean(args[6]), args.length == 8 && Boolean.parseBoolean(args[7]), Set.of(), Set.of()));
            plan.report().forEach(System.out::println);
            install(plan);
            return;
        }
        if (args.length == 4 && args[0].equals("--test-uninstall")) {
            Removal removal = planRemoval(Path.of(args[1]), Path.of(args[2]), Boolean.parseBoolean(args[3]));
            removal.report().forEach(System.out::println);
            uninstall(removal);
            return;
        }
        List<InstallationLocation> targets = args.length == 0 ? locations() : List.of(requestedLocation(args));
        runGui(() -> {
            InstallationLocation location = chooseLocation(targets);
            if (location != null) show(location);
        }, 0);
    }

    private static void runGui(Runnable task, int closedStatus) throws Exception {
        int status = 1;
        try {
            SwingUtilities.invokeAndWait(task);
            status = closedStatus;
        } finally {
            System.exit(status);
        }
    }

    private static void show(InstallationLocation location) {
        LoaderEvidence evidence = loaderEvidence(location.game());
        JCheckBox extras = checkBox("Install optional client mods", true);
        extras.setToolTipText("Adds optional client features such as chat heads, animations, and HUD overlays.");
        JCheckBox resources = checkBox("Resource packs and GUI themes", optionalContent.resources());
        resources.setEnabled(optionalContent.resources());
        resources.setToolTipText(optionalContent.resources()
            ? "Installs the included packs and applies the modpack's enabled list and load order."
            : "This modpack has no resource packs.");
        JCheckBox shaders = checkBox("Shaders and presets", false);
        shaders.setEnabled(optionalContent.shaders());
        shaders.setToolTipText(optionalContent.shaders()
            ? "Installs the included shader packs and presets."
            : "This modpack has no shader packs.");
        JCheckBox replaceConfigs = checkBox("Apply modpack configs", false);
        replaceConfigs.setToolTipText("Overwrites matching mod settings with pack defaults. Leave unchecked to keep yours.");
        boolean hasKeybinds = PACK.optionalFiles() != null && PACK.optionalFiles().contains("keybind-options.txt");
        JCheckBox keybinds = checkBox("Apply modpack keybinds", hasKeybinds);
        keybinds.setEnabled(hasKeybinds);
        keybinds.setToolTipText(hasKeybinds
            ? "Applies the pack's keyboard and mouse bindings. Keeps unrelated Minecraft settings."
            : "This modpack has no keybind preset.");
        JPanel detected = section("Detected installation");
        detected.add(label("Operating system: " + location.operatingSystem(), MUTED, 13, false));
        detected.add(label("Launcher layout: " + location.launcherName(), MUTED, 13, false));
        detected.add(pathLabel("Game folder: " + location.game()));
        if (!location.game().equals(location.launcher()))
            detected.add(pathLabel("Launcher folder: " + location.launcher()));
        try {
            String installed = readInstalledVersion(location.game());
            detected.add(label(installedVersionLabel(installed), installedVersionColor(installed), 13, true));
        } catch (IOException | RuntimeException e) {
            detected.add(label("Installed version: could not read version file", RED, 13, true));
        }
        JPanel settings = section("Install options");
        for (JCheckBox box : List.of(extras, resources, shaders, keybinds, replaceConfigs)) {
            box.setOpaque(false);
            box.setForeground(INK);
            box.setFont(box.getFont().deriveFont(13f));
        }
        Set<String> skippedMods;
        Map<String, Mod> details;
        try {
            details = optionalDetails();
            skippedMods = initialSkippedMods(location.game(), details);
        } catch (IOException | RuntimeException error) {
            JOptionPane.showMessageDialog(null, error.getMessage(), "Cannot list mods", JOptionPane.ERROR_MESSAGE);
            return;
        }
        int total = PACK.optionalMods().size();
        Runnable updateCount = () -> extras.setText("Install optional client mods ("
            + (total - skippedMods.size()) + "/" + total + ")");
        updateCount.run();
        JButton chooseMods = button("Choose mods\u2026", "Choose individual client mods and their dependencies.", false, true);
        chooseMods.addActionListener(event -> {
            try {
                chooseMods(chooseMods, location.game(), skippedMods, details);
                updateCount.run();
            } catch (IOException | RuntimeException error) {
                JOptionPane.showMessageDialog(chooseMods, error.getMessage(), "Cannot list mods", JOptionPane.ERROR_MESSAGE);
            }
        });
        extras.setEnabled(!PACK.optionalMods().isEmpty());
        settings.add(selectionRow(extras, chooseMods));
        settings.add(resources);
        settings.add(shaders);
        settings.add(keybinds);
        Set<String> skippedConfigs = new HashSet<>();
        JButton chooseConfigs = button("Choose configs\u2026", "Select individual config files to install or update.", false, true);
        chooseConfigs.addActionListener(event -> {
            Choices current = new Choices(extras.isSelected(), resources.isSelected(), shaders.isSelected(),
                replaceConfigs.isSelected(), keybinds.isSelected(), skippedConfigs, skippedMods);
            try {
                chooseConfigs(chooseConfigs, location.game(), current, skippedConfigs);
            } catch (IOException error) {
                JOptionPane.showMessageDialog(chooseConfigs, error.getMessage(), "Cannot list configs", JOptionPane.ERROR_MESSAGE);
            }
        });
        settings.add(selectionRow(replaceConfigs, chooseConfigs));
        JButton preview = button("Preview Mods", "Lists all bundled mods and their versions.", false);
        preview.addActionListener(event -> showModPreview(preview));
        JPanel content = new JPanel(new BorderLayout());
        content.setBackground(SURFACE);
        content.add(buildHeader(preview, evidence), BorderLayout.NORTH);
        JPanel body = new JPanel();
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        body.setOpaque(false);
        body.setBorder(BorderFactory.createEmptyBorder(16, 20, 4, 20));
        body.add(detected);
        body.add(Box.createVerticalStrut(12));
        body.add(settings);
        body.add(Box.createVerticalStrut(10));
        body.add(label("Close Minecraft and its launcher before installing.", MUTED, 12, false));
        content.add(body, BorderLayout.CENTER);
        int action = installerAction(content, hasInstallRecord(location.game()));
        if (action < 0 || action == 2) return;
        try {
            Path gameFolder = location.game();
            Path launcherFolder = location.launcher();
            if (action == 1) {
                JCheckBox removeEdits = checkBox("Also remove edited pack configs", false);
                removeEdits.setToolTipText("Removes configs installed by the pack even if you changed them.");
                if (JOptionPane.showConfirmDialog(null, removeEdits, "Uninstall options",
                        JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
                Removal removal = planRemoval(gameFolder, launcherFolder, removeEdits.isSelected());
                if (confirm(removal.report(), "Review uninstall")) {
                    uninstall(removal);
                    JOptionPane.showMessageDialog(null, PACK.name() + " was uninstalled.");
                }
                return;
            }
            Plan plan = plan(gameFolder,
                new Choices(extras.isSelected(), resources.isSelected(), shaders.isSelected(),
                    replaceConfigs.isSelected(), keybinds.isSelected(),
                    replaceConfigs.isSelected() ? skippedConfigs : Set.of(), skippedMods));
            if (!confirm(plan.report(), "Review " + plan.version())) return;
            install(plan);
            JOptionPane.showMessageDialog(null, "Pack " + plan.version()
                + " is ready. Start your existing " + PACK.modLoader() + " " + PACK.modLoaderVersion()
                + " installation for Minecraft " + PACK.minecraftVersion() + ".");
        } catch (Exception e) {
            JOptionPane.showMessageDialog(null, e.getMessage(), "Installation stopped", JOptionPane.ERROR_MESSAGE);
        }
    }

    private static JPanel buildHeader(JButton preview, LoaderEvidence evidence) {
        JPanel header = new JPanel(new BorderLayout(14, 14)) {
            @Override protected void paintComponent(Graphics graphics) {
                super.paintComponent(graphics);
                Graphics2D g = (Graphics2D) graphics.create();
                try {
                    g.setPaint(new GradientPaint(0, 0, NAVY, getWidth(), getHeight(), new Color(0x115760)));
                    g.fillRect(0, 0, getWidth(), getHeight());
                    g.setColor(new Color(0x47D5CE));
                    g.fillRect(0, getHeight() - 3, getWidth(), 3);
                } finally {
                    g.dispose();
                }
            }
        };
        header.setBorder(BorderFactory.createEmptyBorder(20, 22, 18, 22));

        JPanel titleRow = new JPanel(new BorderLayout(14, 0));
        titleRow.setOpaque(false);
        JComponent emblem = new JComponent() {
            @Override protected void paintComponent(Graphics graphics) {
                Graphics2D g = (Graphics2D) graphics.create();
                try {
                    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    g.setColor(new Color(0x18465A));
                    g.fillRoundRect(0, 0, 52, 52, 16, 16);
                    g.setColor(new Color(0x467280));
                    g.drawRoundRect(0, 0, 51, 51, 16, 16);
                    g.translate(9, 9);
                    g.scale(2, 2);
                    HeaderIcon.PACK.draw(g);
                } finally {
                    g.dispose();
                }
            }
        };
        emblem.setPreferredSize(new Dimension(52, 52));
        titleRow.add(emblem, BorderLayout.WEST);
        JPanel heading = new JPanel(new GridLayout(0, 1));
        heading.setOpaque(false);
        heading.add(label(PACK.installerTitle(), Color.WHITE, 25, true));
        heading.add(label(PACK.name(), new Color(0xB6E9E8), 13, false));
        titleRow.add(heading, BorderLayout.CENTER);
        header.add(titleRow, BorderLayout.CENTER);

        JPanel release = new JPanel(new GridBagLayout());
        release.setOpaque(false);
        GridBagConstraints chipPosition = new GridBagConstraints();
        chipPosition.anchor = GridBagConstraints.LINE_START;
        chipPosition.insets = new Insets(0, 0, 0, 7);
        if (evidence == LoaderEvidence.MISSING) {
            chipPosition.gridx = 1;
            chipPosition.insets = new Insets(0, 0, 5, 7);
            JLabel warning = label("\u26A0 Loader missing!", new Color(0xFFDD73), 12, true);
            warning.setToolTipText(loaderInstallMessage());
            release.add(warning, chipPosition);
        }
        chipPosition.gridy = 1;
        chipPosition.gridx = 0;
        chipPosition.insets = new Insets(0, 0, 0, 7);
        release.add(headerChip("Pack " + PACK.version(), HeaderIcon.PACK), chipPosition);
        chipPosition.gridx = 1;
        JLabel loaderChip = headerChip(PACK.modLoader() + " " + PACK.modLoaderVersion(),
            HeaderIcon.forLoader(PACK.modLoader()));
        if (evidence == LoaderEvidence.LAST_LAUNCH)
            loaderChip.setToolTipText("The latest launch log in this game folder reports the required loader and Minecraft versions.");
        release.add(loaderChip, chipPosition);
        chipPosition.gridx = 2;
        chipPosition.weightx = 1;
        release.add(headerChip("Minecraft " + PACK.minecraftVersion(), HeaderIcon.MINECRAFT), chipPosition);
        header.add(release, BorderLayout.SOUTH);

        JPanel previewArea = new JPanel(new GridBagLayout());
        previewArea.setOpaque(false);
        previewArea.add(preview);
        header.add(previewArea, BorderLayout.EAST);
        return header;
    }

    private static JLabel headerChip(String text, Icon icon) {
        JLabel chip = label(text, new Color(0xD7F2F1), 12, true);
        chip.setIcon(icon);
        chip.setIconTextGap(6);
        chip.setOpaque(true);
        chip.setBackground(new Color(0x1B455B));
        chip.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(new Color(0x467280), 1, true),
            BorderFactory.createEmptyBorder(4, 8, 4, 8)));
        return chip;
    }

    private enum HeaderIcon implements Icon {
        PACK, FABRIC, FORGE, NEOFORGE, QUILT, MINECRAFT, GENERIC_LOADER;

        static HeaderIcon forLoader(String loader) {
            String name = loader.toLowerCase(Locale.ROOT).replaceAll("[^a-z]", "");
            if (name.contains("neoforge")) return NEOFORGE;
            if (name.contains("forge")) return FORGE;
            if (name.contains("fabric")) return FABRIC;
            if (name.contains("quilt")) return QUILT;
            return GENERIC_LOADER;
        }

        @Override public int getIconWidth() { return 16; }
        @Override public int getIconHeight() { return 16; }

        @Override public void paintIcon(Component component, Graphics graphics, int x, int y) {
            Graphics2D g = (Graphics2D) graphics.create();
            try {
                g.translate(x, y);
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                draw(g);
            } finally {
                g.dispose();
            }
        }

        void draw(Graphics2D g) {
            switch (this) {
                case PACK -> {
                    g.setColor(new Color(0x83F3E2));
                    g.setStroke(new BasicStroke(1.35f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                    g.drawLine(8, 2, 8, 14);
                    g.drawPolyline(new int[]{6, 8, 10}, new int[]{4, 2, 4}, 3);
                    g.drawPolyline(new int[]{3, 3, 5, 11, 13, 13}, new int[]{5, 8, 10, 10, 8, 5}, 6);
                    g.drawPolyline(new int[]{1, 3, 5}, new int[]{7, 5, 7}, 3);
                    g.drawPolyline(new int[]{11, 13, 15}, new int[]{7, 5, 7}, 3);
                }
                case FABRIC -> {
                    fill(g, 0xD9B784, new int[]{3, 12, 14, 11, 2}, new int[]{2, 2, 5, 14, 14});
                    fill(g, 0xFFE1AD, new int[]{3, 12, 10, 1}, new int[]{2, 2, 11, 11});
                    fill(g, 0xA77B46, new int[]{10, 14, 12, 9}, new int[]{11, 5, 12, 14});
                }
                case FORGE -> fill(g, 0xC5D8E5, new int[]{1, 15, 13, 10, 10, 13, 13, 3, 3, 6, 6, 3},
                    new int[]{4, 4, 7, 8, 10, 11, 13, 13, 11, 10, 8, 7});
                case NEOFORGE -> {
                    fill(g, 0xF58B43, new int[]{9, 10, 13, 14, 12, 8, 4, 2, 3, 6, 6},
                        new int[]{1, 6, 4, 9, 13, 15, 13, 10, 7, 9, 5});
                    fill(g, 0xFFE2A4, new int[]{8, 11, 10, 8, 6, 5}, new int[]{7, 10, 13, 14, 13, 11});
                }
                case QUILT -> {
                    fill(g, 0xE2B7FF, new int[]{8, 14, 8, 2}, new int[]{1, 4, 7, 4});
                    fill(g, 0xA98AED, new int[]{2, 8, 8, 2}, new int[]{5, 8, 14, 11});
                    fill(g, 0xC65BDE, new int[]{8, 14, 14, 8}, new int[]{8, 5, 11, 14});
                }
                case MINECRAFT -> {
                    fill(g, 0x967053, new int[]{1, 8, 8, 1}, new int[]{5, 8, 15, 11});
                    fill(g, 0x785339, new int[]{8, 15, 15, 8}, new int[]{8, 5, 11, 15});
                    fill(g, 0x89C65B, new int[]{8, 15, 8, 1}, new int[]{2, 5, 9, 5});
                    fill(g, 0x559942, new int[]{1, 8, 8, 4, 1}, new int[]{5, 9, 10, 9, 7});
                    fill(g, 0x3B7934, new int[]{8, 15, 15, 12, 8}, new int[]{9, 5, 7, 9, 10});
                }
                case GENERIC_LOADER -> {
                    g.setColor(new Color(0xAFC9DD));
                    g.drawRoundRect(2, 2, 11, 11, 3, 3);
                    g.drawRect(5, 5, 5, 5);
                }
            }
        }

        private static void fill(Graphics2D g, int color, int[] x, int[] y) {
            g.setColor(new Color(color));
            g.fillPolygon(x, y, x.length);
        }
    }

    private static JLabel label(String text, Color color, float size, boolean bold) {
        JLabel label = new JLabel();
        label.putClientProperty("html.disable", true);
        label.setText(text);
        label.setForeground(color);
        label.setFont(label.getFont().deriveFont(bold ? Font.BOLD : Font.PLAIN, size));
        return label;
    }

    private static JComponent pathLabel(String text) {
        JTextArea area = new JTextArea(text, 0, 57);
        area.setEditable(false);
        area.setFocusable(false);
        area.setOpaque(false);
        area.setLineWrap(true);
        area.setForeground(MUTED);
        area.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        return area;
    }

    private static JPanel section(String title) {
        JPanel panel = new JPanel(new GridLayout(0, 1, 0, 6));
        panel.setBackground(Color.WHITE);
        panel.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(BORDER),
            BorderFactory.createEmptyBorder(12, 14, 12, 14)));
        panel.add(label(title, INK, 15, true));
        return panel;
    }

    private static int installerAction(JPanel content, boolean installed) {
        JDialog dialog = new JDialog((Frame) null, PACK.installerTitle(), true);
        dialog.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
        dialog.setResizable(false);
        JButton install = button("Install / Update", "Reviews changes before installing or updating the pack.", true);
        JButton uninstall = button("Uninstall", installed
            ? "Reviews removal of this pack's files."
            : "This pack has not been installed in the detected game folder.", false);
        uninstall.setEnabled(installed);
        JButton cancel = button("Cancel", "Closes the installer without making changes.", false);
        JButton[] buttons = {install, uninstall, cancel};
        int[] action = {-1};
        for (int i = 0; i < buttons.length; i++) {
            int choice = i;
            buttons[i].addActionListener(event -> {
                action[0] = choice;
                dialog.dispose();
            });
        }
        JPanel footer = new JPanel(new FlowLayout(FlowLayout.TRAILING, 8, 0));
        footer.setOpaque(false);
        footer.setBorder(BorderFactory.createEmptyBorder(10, 12, 16, 12));
        footer.add(uninstall);
        footer.add(cancel);
        footer.add(install);
        content.add(footer, BorderLayout.SOUTH);
        dialog.setContentPane(content);
        dialog.getRootPane().setDefaultButton(install);
        dialog.getRootPane().registerKeyboardAction(event -> dialog.dispose(),
            KeyStroke.getKeyStroke("ESCAPE"), JComponent.WHEN_IN_FOCUSED_WINDOW);
        dialog.pack();
        dialog.setLocationRelativeTo(null);
        dialog.setVisible(true);
        return action[0];
    }

    // A null filter includes every pack default, even for skipped optional content.
    private static Map<String, String> configHashes(Choices filter) throws IOException {
        Map<String, String> hashes = new TreeMap<>();
        if (PACK.formatVersion() == 2) {
            Set<String> paths = new TreeSet<>(PACK.requiredFiles());
            for (String name : PACK.optionalFiles())
                if (filter == null || selected(name, filter)) paths.add(name);
            try (ZipFile zip = new ZipFile(assets.toFile())) {
                for (String name : paths) {
                    if (!isConfig(name)) continue;
                    ZipEntry entry = zip.getEntry(name);
                    if (entry == null || entry.isDirectory()) throw new IOException("Missing config: " + name);
                    try (InputStream input = zip.getInputStream(entry)) {
                        hashes.put(name, hash(input.readAllBytes()));
                    }
                }
            }
        } else {
            for (String archive : Arrays.asList(PACK.baseArchive(), PACK.optionalArchive())) {
                if (archive == null) continue;
                try (ZipInputStream zip = new ZipInputStream(asset(archive))) {
                    for (ZipEntry entry; (entry = zip.getNextEntry()) != null;) {
                        String name = entry.getName();
                        if (!entry.isDirectory() && isConfig(name)
                                && (filter == null || archive.equals(PACK.baseArchive()) || selected(name, filter)))
                            hashes.put(name, hash(zip.readAllBytes()));
                    }
                }
            }
        }
        return hashes;
    }

    private static JLabel configBadge(JsonObject history, String path, String currentHash) {
        if (history == null) return null;
        JsonElement previous = history.get(path);
        if (previous != null && (!previous.isJsonPrimitive() || currentHash.equals(previous.getAsString()))) return null;
        boolean added = previous == null;
        JLabel badge = label(added ? "NEW" : "UPDATED", added ? YELLOW : GREEN, 11, true);
        badge.setOpaque(true);
        badge.setBackground(added ? new Color(0xFFEB91) : new Color(0xD6F5E4));
        badge.setBorder(BorderFactory.createEmptyBorder(3, 8, 3, 8));
        badge.setToolTipText(added ? "Added since your last installation." : "The pack default changed since your last installation.");
        return badge;
    }

    private static JButton button(String text, String tooltip, boolean primary) {
        return button(text, tooltip, primary, false);
    }

    private static JButton button(String text, String tooltip, boolean primary, boolean sliders) {
        JButton button = new JButton(text) {
            @Override protected void paintComponent(Graphics graphics) {
                Graphics2D g = (Graphics2D) graphics.create();
                try {
                    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    boolean active = getModel().isRollover() || isFocusOwner();
                    boolean pressed = getModel().isPressed() && getModel().isArmed();
                    Color fill;
                    if (!isEnabled()) fill = SURFACE;
                    else if (primary || isSelected()) fill = pressed ? NAVY : active ? new Color(0x095861) : AQUA;
                    else fill = pressed ? new Color(0xBCE3E5) : active ? new Color(0xD5F0F1) : new Color(0xEAF7F7);
                    g.setColor(fill);
                    g.fillRoundRect(0, 0, getWidth(), getHeight(), 14, 14);
                    g.setColor(!isEnabled() ? BORDER : primary ? NAVY : active ? AQUA : new Color(0x92CACE));
                    g.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 14, 14);
                    if (sliders) {
                        g.translate(12, getHeight() / 2);
                        g.setColor(AQUA);
                        g.setStroke(new BasicStroke(1.6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                        for (int y = -5; y <= 5; y += 5) {
                            g.drawLine(0, y, 14, y);
                            g.fillOval(y == 0 ? 8 : 2, y - 2, 5, 5);
                        }
                    }
                } finally {
                    g.dispose();
                }
                super.paintComponent(graphics);
            }
        };
        button.setContentAreaFilled(false);
        button.setFocusPainted(false);
        button.setRolloverEnabled(true);
        button.setForeground(primary ? Color.WHITE : AQUA);
        button.setFont(button.getFont().deriveFont(Font.BOLD, 13f));
        button.setBorder(BorderFactory.createEmptyBorder(8, sliders ? 34 : 13, 8, 13));
        button.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        button.setToolTipText(tooltip);
        return button;
    }

    private static JCheckBox checkBox(String text, boolean selected) {
        JCheckBox box = new JCheckBox(text, selected);
        box.setOpaque(false);
        box.setForeground(INK);
        box.setFont(box.getFont().deriveFont(Font.PLAIN, 13f));
        box.setIconTextGap(8);
        box.setRolloverEnabled(true);
        Icon mark = new Icon() {
            public int getIconWidth() { return 20; }
            public int getIconHeight() { return 20; }

            public void paintIcon(Component component, Graphics graphics, int x, int y) {
                Graphics2D g = (Graphics2D) graphics.create();
                try {
                    g.translate(x, y);
                    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    boolean active = box.getModel().isRollover() || box.isFocusOwner();
                    Color accent = box.isEnabled() ? (active ? NAVY : AQUA) : new Color(0x9EADB7);
                    g.setColor(box.isSelected() ? accent : active ? new Color(0xD5F0F1) : Color.WHITE);
                    g.fillRoundRect(1, 1, 18, 18, 7, 7);
                    g.setStroke(new BasicStroke(1.5f));
                    g.setColor(box.isEnabled() ? accent : BORDER);
                    g.drawRoundRect(1, 1, 17, 17, 7, 7);
                    if (box.isSelected()) {
                        g.setColor(Color.WHITE);
                        g.setStroke(new BasicStroke(2.2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                        g.drawPolyline(new int[]{5, 9, 15}, new int[]{10, 14, 6}, 3);
                    }
                } finally {
                    g.dispose();
                }
            }
        };
        box.setIcon(mark);
        box.setSelectedIcon(mark);
        box.setDisabledIcon(mark);
        box.setDisabledSelectedIcon(mark);
        return box;
    }

    private static boolean listDialog(Component parent, String title, JPanel toolbar,
                                      JComponent rows, JLabel hint, boolean editable) {
        JDialog dialog = new JDialog(SwingUtilities.getWindowAncestor(parent), title, Dialog.ModalityType.APPLICATION_MODAL);
        dialog.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
        dialog.setResizable(false);
        JPanel panel = new JPanel(new BorderLayout(0, 10));
        panel.setBackground(SURFACE);
        panel.setBorder(BorderFactory.createEmptyBorder(12, 16, 14, 16));
        toolbar.setOpaque(false);
        panel.add(toolbar, BorderLayout.NORTH);
        JScrollPane scroll = new JScrollPane(rows);
        scroll.setBorder(BorderFactory.createLineBorder(BORDER));
        scroll.getViewport().setBackground(Color.WHITE);
        scroll.setPreferredSize(new Dimension(560, 340));
        scroll.getVerticalScrollBar().setUnitIncrement(28);
        panel.add(scroll, BorderLayout.CENTER);
        JPanel footer = new JPanel(new BorderLayout(0, 8));
        footer.setOpaque(false);
        footer.add(hint, BorderLayout.NORTH);
        JPanel actions = new JPanel(new FlowLayout(FlowLayout.TRAILING, 6, 0));
        actions.setOpaque(false);
        boolean[] accepted = {false};
        if (editable) {
            JButton cancel = button("Cancel", "Discard selection changes.", false);
            cancel.addActionListener(event -> dialog.dispose());
            actions.add(cancel);
        }
        JButton done = button(editable ? "Apply selection" : "Close",
            editable ? "Use these choices for this installation." : "Return to the installer.", true);
        done.addActionListener(event -> {
            accepted[0] = true;
            dialog.dispose();
        });
        actions.add(done);
        footer.add(actions, BorderLayout.SOUTH);
        panel.add(footer, BorderLayout.SOUTH);
        dialog.setContentPane(panel);
        dialog.getRootPane().setDefaultButton(done);
        dialog.getRootPane().registerKeyboardAction(event -> dialog.dispose(),
            KeyStroke.getKeyStroke("ESCAPE"), JComponent.WHEN_IN_FOCUSED_WINDOW);
        dialog.pack();
        dialog.setLocationRelativeTo(parent);
        dialog.setVisible(true);
        return accepted[0];
    }

    private static JPanel selectionRow(JCheckBox option, JButton picker) {
        JPanel row = new JPanel(new BorderLayout(8, 0));
        row.setOpaque(false);
        row.add(option, BorderLayout.CENTER);
        row.add(picker, BorderLayout.EAST);
        row.setPreferredSize(row.getPreferredSize());
        picker.setVisible(option.isEnabled() && option.isSelected());
        option.addItemListener(event -> picker.setVisible(option.isEnabled() && option.isSelected()));
        return row;
    }

    private static Map<String, Mod> optionalDetails() throws IOException {
        Map<String, Mod> details = new HashMap<>();
        if (PACK.formatVersion() == 2) {
            try (ZipFile zip = new ZipFile(assets.toFile())) {
                for (PackMod listed : PACK.optionalMods()) {
                    ZipEntry entry = zip.getEntry(listed.path());
                    if (entry == null) throw new IOException("Missing mod: " + listed.path());
                    try (InputStream input = zip.getInputStream(entry)) {
                        details.put(listed.id(), mod(input.readAllBytes()));
                    }
                }
            }
        } else {
            try (ZipInputStream zip = new ZipInputStream(asset(PACK.optionalArchive()))) {
                for (ZipEntry entry; (entry = zip.getNextEntry()) != null;) {
                    if (!isMod(entry.getName())) continue;
                    Mod detail = mod(zip.readAllBytes());
                    details.put(detail.id(), detail);
                }
            }
        }
        return details;
    }

    private static String filename(PackMod mod) {
        String path = mod.path();
        return path == null ? mod.id() : path.substring(path.lastIndexOf('/') + 1);
    }

    private static JPanel modTile(JComponent heading, String filename) {
        JPanel row = new JPanel(new BorderLayout(0, 2));
        row.setBackground(Color.WHITE);
        row.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, BORDER),
            BorderFactory.createEmptyBorder(5, 8, 7, 8)));
        row.add(heading, BorderLayout.NORTH);
        JLabel file = label(filename, MUTED, 11, false);
        file.setBorder(BorderFactory.createEmptyBorder(0, 32, 0, 0));
        row.add(file, BorderLayout.SOUTH);
        return row;
    }

    private static JLabel tileDetail(String text) {
        JLabel detail = label(text, INK, 12, false);
        detail.setBorder(BorderFactory.createEmptyBorder(0, 32, 0, 0));
        return detail;
    }

    private record InstalledMod(String version, Path jar) {}

    private static Map<String, List<InstalledMod>> installedMods(Path game) throws IOException {
        Map<String, List<InstalledMod>> versions = new HashMap<>();
        Path folder = game.resolve("mods");
        if (!Files.isDirectory(folder)) return versions;
        try (var files = Files.list(folder)) {
            for (Path jar : files.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".jar")
                    && !p.getFileName().toString().startsWith(".")).sorted().toList()) {
                try (ZipFile zip = new ZipFile(jar.toFile())) {
                    ZipEntry entry = zip.getEntry("fabric.mod.json");
                    if (entry == null) continue;
                    try (Reader reader = new InputStreamReader(zip.getInputStream(entry), StandardCharsets.UTF_8)) {
                        JsonObject meta = JsonParser.parseReader(reader).getAsJsonObject();
                        String id = meta.get("id").getAsString();
                        String version = meta.get("version").getAsString();
                        versions.computeIfAbsent(id, key -> new ArrayList<>()).add(new InstalledMod(version, jar));
                    }
                } catch (IOException | RuntimeException ignored) {
                    // Ignore unreadable JARs just as the install planner does.
                }
            }
        }
        return versions;
    }

    private static String modUpdateStatus(String installed, String offered) {
        // Compare numeric releases with matching qualifiers, ignoring build metadata.
        var pattern = java.util.regex.Pattern.compile("[vV]?([0-9]+(?:[.][0-9]+)*)([^+]*)(?:[+].*)?");
        var local = pattern.matcher(installed);
        var pack = pattern.matcher(offered);
        if (local.matches() && pack.matches() && local.group(2).equals(pack.group(2))) {
            String[] a = local.group(1).split("[.]"), b = pack.group(1).split("[.]");
            for (int i = 0; i < Math.max(a.length, b.length); i++) {
                int diff = new java.math.BigInteger(i < a.length ? a[i] : "0")
                    .compareTo(new java.math.BigInteger(i < b.length ? b[i] : "0"));
                if (diff < 0) return "New version available";
                if (diff > 0) return "Newer version installed";
            }
        }
        return "Check version";
    }

    private static JLabel modStatus(PackMod mod, List<String> versions) {
        if (versions.isEmpty()) return label("Not installed", RED, 12, true);
        if (versions.size() == 1 && versions.contains(mod.version())) return label("Installed", GREEN, 12, true);
        JLabel status = label(versions.size() > 1 ? "Multiple copies"
            : modUpdateStatus(versions.get(0), mod.version()), YELLOW, 12, true);
        status.setToolTipText("Installed: " + String.join(", ", versions));
        return status;
    }

    private static Set<String> initialSkippedMods(Path game, Map<String, Mod> details) throws IOException {
        Set<String> enabled = new HashSet<>(installedMods(game).keySet());
        enabled.retainAll(details.keySet());
        includeDependencies(details, enabled);
        Set<String> skipped = new HashSet<>(details.keySet());
        skipped.removeAll(enabled);
        return skipped;
    }

    private static Set<String> includeDependencies(Map<String, Mod> details, Set<String> enabled) {
        Map<String, String> providers = new HashMap<>();
        for (Mod mod : details.values()) {
            for (String id : mod.provides()) providers.putIfAbsent(id, mod.id());
        }
        Deque<String> pending = new ArrayDeque<>(enabled);
        Set<String> locked = new HashSet<>();
        while (!pending.isEmpty()) {
            Mod mod = details.get(pending.removeFirst());
            for (String dependency : mod.needs()) {
                if (mod.provides().contains(dependency)) continue;
                String id = details.containsKey(dependency) ? dependency : providers.get(dependency);
                if (id == null) continue;
                locked.add(id);
                if (enabled.add(id)) pending.addLast(id);
            }
        }
        return locked;
    }

    private static void chooseMods(Component parent, Path game, Set<String> skipped,
                                   Map<String, Mod> details) throws IOException {
        Map<String, List<InstalledMod>> installed = installedMods(game);
        Map<String, String> previous = managedFiles(hasInstallRecord(game) ? object(game.resolve(STATE)) : new JsonObject());
        Map<String, JCheckBox> boxes = new LinkedHashMap<>();
        JPanel rows = new JPanel(new GridLayout(0, 1));
        rows.setBackground(Color.WHITE);
        for (PackMod listed : sortedMods(PACK.optionalMods())) {
            Mod detail = details.get(listed.id());
            if (detail == null) throw new IOException("Missing mod: " + listed.path());
            JCheckBox box = checkBox(listed.title(), !skipped.contains(listed.id()));
            box.putClientProperty("html.disable", true);
            box.setFont(box.getFont().deriveFont(Font.BOLD));
            boxes.put(listed.id(), box);
            JPanel heading = new JPanel(new BorderLayout(8, 0));
            heading.setOpaque(false);
            heading.add(box, BorderLayout.CENTER);
            List<InstalledMod> copies = installed.getOrDefault(listed.id(), List.of());
            JLabel status = modStatus(listed, copies.stream().map(InstalledMod::version).toList());
            if (!copies.isEmpty()) {
                int removable = 0;
                for (InstalledMod copy : copies) {
                    String path = "mods/" + copy.jar().getFileName();
                    if (ownedUnchanged(previous, path, safePath(game, path))) removable++;
                }
                String original = status.getText();
                Color color = status.getForeground();
                String tooltip = status.getToolTipText();
                boolean remove = removable > 0;
                String explanation = remove ? removable + " of " + copies.size() + " copies will be removed on confirmation."
                    : "The installer keeps modified or unmanaged files.";
                Runnable update = () -> {
                    status.setText(box.isSelected() ? original : remove ? "Marked for removal" : "Will be kept");
                    status.setForeground(box.isSelected() ? color : remove ? RED : MUTED);
                    status.setToolTipText(box.isSelected() ? tooltip : explanation);
                };
                box.addItemListener(event -> update.run());
                update.run();
            }
            heading.add(status, BorderLayout.EAST);
            JPanel row = modTile(heading, filename(listed));
            String summary = detail.description();
            if (summary.isBlank()) summary = "No description provided by the author.";
            if (summary.length() > 120) {
                int end = summary.lastIndexOf(' ', 117);
                summary = summary.substring(0, end > 0 ? end : 117).stripTrailing() + "...";
            }
            JTextArea description = new JTextArea(summary, 2, 1);
            description.setFont(box.getFont().deriveFont(Font.PLAIN, 12f));
            description.setEditable(false);
            description.setFocusable(false);
            description.setForeground(INK);
            description.setLineWrap(true);
            description.setWrapStyleWord(true);
            description.setBorder(BorderFactory.createEmptyBorder(0, 32, 0, 0));
            row.add(description, BorderLayout.CENTER);
            rows.add(row);
        }
        JLabel hint = label(" ", MUTED, 12, false);
        Runnable refresh = () -> {
            Set<String> enabled = new HashSet<>();
            boxes.forEach((id, box) -> { if (box.isSelected()) enabled.add(id); });
            Set<String> locked = includeDependencies(details, enabled);
            boxes.forEach((id, box) -> {
                box.setSelected(enabled.contains(id));
                box.setEnabled(!locked.contains(id));
                box.setToolTipText(locked.contains(id) ? "Required by another selected mod." : null);
            });
            hint.setText(enabled.size() + " of " + boxes.size() + " selected. Required libraries are checked automatically.");
        };
        boxes.values().forEach(box -> box.addActionListener(event -> refresh.run()));
        JPanel toolbar = new JPanel(new FlowLayout(FlowLayout.LEADING, 4, 0));
        for (boolean select : new boolean[]{true, false}) {
            JButton toggle = button(select ? "Select all" : "Clear all",
                select ? "Include all optional mods." : "Skip all optional mods.", false);
            toggle.addActionListener(event -> {
                boxes.values().forEach(box -> box.setSelected(select));
                refresh.run();
            });
            toolbar.add(toggle);
        }
        refresh.run();
        if (!listDialog(parent, "Choose optional client mods", toolbar, rows, hint, true)) return;
        skipped.clear();
        boxes.forEach((id, box) -> { if (!box.isSelected()) skipped.add(id); });
    }

    private static void chooseConfigs(Component parent, Path game, Choices choices,
                                      Set<String> skipped) throws IOException {
        Map<String, JCheckBox> boxes = new LinkedHashMap<>();
        JPanel rows = new JPanel(new GridLayout(0, 1));
        rows.setBackground(Color.WHITE);
        JsonObject state = hasInstallRecord(game) ? object(game.resolve(STATE)) : new JsonObject();
        JsonObject history = state.has("knownConfigs") && state.get("knownConfigs").isJsonObject()
            ? state.getAsJsonObject("knownConfigs") : null;
        for (var entry : configHashes(choices).entrySet()) {
            String path = entry.getKey();
            Path local = safePath(game, path);
            boolean exists = Files.exists(local);
            boolean matches = Files.isRegularFile(local) && entry.getValue().equals(hash(Files.readAllBytes(local)));
            PackMod owner = configDisplayMod(path);
            JCheckBox box = checkBox(owner == null ? "Unknown mod  \u2022  Version unavailable" : owner.title(),
                !skipped.contains(path));
            box.putClientProperty("html.disable", true);
            box.setFont(box.getFont().deriveFont(Font.BOLD));
            box.setOpaque(false);
            box.setForeground(INK);
            box.setToolTipText("Uncheck to leave this file untouched.");
            boxes.put(path, box);
            JPanel heading = new JPanel(new BorderLayout(8, 0));
            heading.setOpaque(false);
            heading.add(box, BorderLayout.CENTER);
            JLabel badge = configBadge(history, path, entry.getValue());
            JLabel status = label("", MUTED, 12, true);
            Runnable refresh = () -> {
                if (!box.isSelected() || (exists && !choices.replaceConfigs())) {
                    status.setText(exists ? "Will be kept" : "Skipped");
                    status.setForeground(MUTED);
                } else {
                    status.setText(matches ? "Up to date" : exists ? "Will be replaced" : "Will be installed");
                    status.setForeground(matches ? GREEN : exists ? YELLOW : AQUA);
                }
            };
            box.addItemListener(event -> refresh.run());
            refresh.run();
            JPanel indicators = new JPanel(new BorderLayout(8, 0));
            indicators.setOpaque(false);
            if (badge != null) indicators.add(badge, BorderLayout.WEST);
            indicators.add(status, BorderLayout.EAST);
            heading.add(indicators, BorderLayout.EAST);
            rows.add(modTile(heading, path));
        }
        if (boxes.isEmpty()) {
            JOptionPane.showMessageDialog(parent, "No configs are available for the selected options.");
            return;
        }
        JPanel toolbar = new JPanel(new FlowLayout(FlowLayout.LEADING, 4, 0));
        JButton all = button("Select all", "Include every listed config.", false);
        JButton none = button("Clear all", "Skip every listed config.", false);
        all.addActionListener(event -> boxes.values().forEach(box -> box.setSelected(true)));
        none.addActionListener(event -> boxes.values().forEach(box -> box.setSelected(false)));
        toolbar.add(all);
        toolbar.add(none);
        JLabel hint = label("Checked files use pack defaults. Unchecked files stay untouched.", MUTED, 12, false);
        if (!listDialog(parent, "Choose mod configs", toolbar, rows, hint, true)) return;
        boxes.forEach((path, box) -> {
            if (box.isSelected()) skipped.remove(path);
            else skipped.add(path);
        });
    }

    private static void showModPreview(Component parent) {
        JPanel toolbar = new JPanel(new FlowLayout(FlowLayout.LEADING, 4, 0));
        JList<PackMod> mods = new JList<>();
        mods.setBackground(Color.WHITE);
        mods.setSelectionBackground(new Color(0xD5F0F1));
        mods.setCellRenderer((list, mod, index, selected, focused) -> {
            JLabel title = label(mod.title(), INK, 13, true);
            title.setBorder(BorderFactory.createEmptyBorder(4, 32, 4, 0));
            JPanel row = modTile(title, filename(mod));
            row.add(tileDetail("Mod ID: " + mod.id()), BorderLayout.CENTER);
            if (selected) row.setBackground(list.getSelectionBackground());
            return row;
        });
        JLabel hint = label(" ", MUTED, 12, false);
        List<JButton> groups = new ArrayList<>();
        previewMods().forEach((group, entries) -> {
            String description = switch (group) {
                case "Required" -> "Mods included with every installation.";
                case "Optional" -> "Mods installed according to your selected options.";
                default -> "Dependencies included inside other mod JARs.";
            };
            JButton tab = button(group + " (" + entries.size() + ")", description, false);
            groups.add(tab);
            toolbar.add(tab);
            tab.addActionListener(event -> {
                groups.forEach(groupButton -> groupButton.setSelected(groupButton == tab));
                mods.setListData(entries.toArray(PackMod[]::new));
                if (!entries.isEmpty()) mods.ensureIndexIsVisible(0);
                hint.setText(description);
            });
            tab.addItemListener(event -> tab.setForeground(tab.isSelected() ? Color.WHITE : AQUA));
            if (groups.size() == 1) tab.doClick(0);
        });
        listDialog(parent, "Preview mods", toolbar, mods, hint, false);
    }

    private static Map<String, List<PackMod>> previewMods() {
        Map<String, List<PackMod>> preview = new LinkedHashMap<>();
        preview.put("Required", sortedMods(PACK.requiredMods()));
        preview.put("Optional", sortedMods(PACK.optionalMods()));
        preview.put("Bundled dependencies", sortedMods(PACK.bundledDependencies()));
        return preview;
    }

    private static List<PackMod> sortedMods(List<PackMod> mods) {
        return mods.stream().sorted(Comparator.comparing(PackMod::name, String.CASE_INSENSITIVE_ORDER)).toList();
    }

    private static boolean confirm(List<String> report, String title) {
        JTextArea area = new JTextArea(String.join("\n", report), 18, 68);
        area.setEditable(false);
        area.setCaretPosition(0);
        return JOptionPane.showConfirmDialog(null, new JScrollPane(area), title,
            JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) == JOptionPane.OK_OPTION;
    }

    private static InstallationLocation detectLocation() {
        String os = System.getProperty("os.name");
        String normalized = os.toLowerCase(Locale.ROOT);
        Path home = Path.of(System.getProperty("user.home"));
        Path launcherSettingsRoot = home;
        Path launcher;
        if (normalized.startsWith("windows")) {
            os = "Windows";
            String appData = System.getenv("APPDATA");
            launcherSettingsRoot = appData == null || appData.isBlank() ? home.resolve("AppData/Roaming") : Path.of(appData);
            launcher = launcherSettingsRoot.resolve(".minecraft");
        } else if (normalized.startsWith("mac") || normalized.equals("darwin")) {
            os = "macOS";
            launcher = home.resolve("Library/Application Support/minecraft");
        } else {
            launcher = home.resolve(".minecraft");
        }
        launcher = launcher.toAbsolutePath().normalize();
        Path game = detectGameFolder(launcher).toAbsolutePath().normalize();
        InstallationLocation standard = new InstallationLocation(os, "Standard Minecraft", launcher, game);
        Path settings = launcherSettingsRoot.resolve(".tlauncher/tlauncher-2.0.properties");
        Optional<InstallationLocation> tlauncher = detectTLauncher(os, launcher, settings);
        if (tlauncher.isPresent()) {
            InstallationLocation alternate = tlauncher.get();
            if (hasInstallRecord(alternate.game()) || !hasInstallRecord(game)
                    && (launcher.equals(alternate.launcher()) || loaderEvidence(game) == LoaderEvidence.MISSING)) return alternate;
        }
        return standard;
    }

    private static InstallationLocation requestedLocation(String[] args) throws IOException {
        if (args.length == 0) return preferredLocation(locations());
        if (args.length != 2 || !args[0].equals("--game-dir"))
            throw new IOException("Usage: java -jar Triton-ModPack-Installer.jar [--game-dir <folder>]");
        Path game = Path.of(args[1]).toAbsolutePath().normalize();
        if (!Files.isDirectory(game)) throw new IOException("Game folder does not exist: " + game);
        return new InstallationLocation(System.getProperty("os.name"), "Explicit game folder", game, game);
    }

    private static boolean prismFolder(Path game) {
        return game.getParent() != null && Set.of("minecraft", ".minecraft").contains(game.getFileName().toString())
            && Files.isRegularFile(game.getParent().resolve("mmc-pack.json"));
    }

    private static boolean prismMatches(Path game) {
        try {
            Path instance = game.getParent();
            JsonArray components = object(instance.resolve("mmc-pack.json")).getAsJsonArray("components");
            if (components == null) return false;
            String loaderId = switch (HeaderIcon.forLoader(PACK.modLoader())) {
                case FABRIC -> "net.fabricmc.fabric-loader";
                case QUILT -> "org.quiltmc.quilt-loader";
                case FORGE -> "net.minecraftforge";
                case NEOFORGE -> "net.neoforged";
                default -> throw new IllegalArgumentException("Unknown loader");
            };
            boolean mc = false, modloader = false;
            for (JsonElement value : components) {
                JsonObject c = value.getAsJsonObject();
                if (!c.has("uid") || !c.has("version")) continue;
                String id = c.get("uid").getAsString(), version = c.get("version").getAsString();
                if (id.equals("net.minecraft") && version.equals(PACK.minecraftVersion())) mc = true;
                if (id.equals(loaderId) && version.equals(PACK.modLoaderVersion())) modloader = true;
            }
            return mc && modloader;
        } catch (IOException | RuntimeException e) { return false; }
    }

    private static List<InstallationLocation> locations() {
        InstallationLocation standard = detectLocation();
        Path home = Path.of(System.getProperty("user.home"));
        List<Path> roots = switch (standard.operatingSystem()) {
            case "Windows" -> List.of(Path.of(System.getenv().getOrDefault("APPDATA",
                home.resolve("AppData/Roaming").toString())).resolve("PrismLauncher"));
            case "macOS" -> List.of(home.resolve("Library/Application Support/PrismLauncher"));
            default -> List.of(Path.of(System.getenv().getOrDefault("XDG_DATA_HOME",
                home.resolve(".local/share").toString())).resolve("PrismLauncher"),
                home.resolve(".var/app/org.prismlauncher.PrismLauncher/data/PrismLauncher"));
        };
        Map<Path, InstallationLocation> choices = new LinkedHashMap<>();
        for (Path root : roots) {
            Set<Path> folders = new LinkedHashSet<>();
            String primary = "instances";
            try {
                for (String line : Files.readAllLines(root.resolve("prismlauncher.cfg"))) {
                    if (line.startsWith("InstanceDir=")) primary = line.substring("InstanceDir=".length()).strip();
                    if (line.startsWith("AdditionalInstanceDirs=")) {
                        for (JsonElement entry : JsonParser.parseString(line.substring(line.indexOf('=') + 1)).getAsJsonArray()) {
                            if (entry.isJsonPrimitive() && entry.getAsJsonPrimitive().isString())
                                folders.add(root.resolve(entry.getAsString()).normalize());
                        }
                    }
                }
            } catch (IOException | RuntimeException ignored) {}
            try {
                folders.add(root.resolve(primary.isBlank() ? "instances" : primary).normalize());
            } catch (InvalidPathException ignored) {}
            for (Path instances : folders) {
                try (var dirs = Files.list(instances)) {
                    dirs.filter(Files::isDirectory).sorted().forEach(instance -> {
                        for (String folder : List.of("minecraft", ".minecraft")) {
                            Path game = instance.resolve(folder).toAbsolutePath().normalize();
                            if (Files.isDirectory(game) && prismFolder(game) && prismMatches(game)) {
                                choices.putIfAbsent(game, new InstallationLocation(standard.operatingSystem(),
                                    "Prism Launcher - " + instance.getFileName(), root, game));
                                break;
                            }
                        }
                    });
                } catch (IOException | UncheckedIOException | SecurityException ignored) {}
            }
        }
        if (choices.isEmpty() || Files.isDirectory(standard.game()))
            choices.putIfAbsent(standard.game(), standard);
        return List.copyOf(choices.values());
    }

    private static InstallationLocation preferredLocation(List<InstallationLocation> choices) {
        return choices.stream().filter(x -> hasInstallRecord(x.game())).findFirst().orElse(choices.get(0));
    }

    private static InstallationLocation chooseLocation(List<InstallationLocation> choices) {
        InstallationLocation preferred = preferredLocation(choices);
        if (choices.size() == 1) return preferred;
        JComboBox<String> picker = new JComboBox<>();
        for (InstallationLocation x : choices)
            picker.addItem(x.launcherName() + (hasInstallRecord(x.game()) ? " (installed)" : ""));
        picker.setSelectedIndex(choices.indexOf(preferred));
        JTextField path = new JTextField(42);
        path.setEditable(false);
        Runnable refresh = () -> {
            path.setText(choices.get(picker.getSelectedIndex()).game().toString());
            path.setCaretPosition(path.getText().length());
            path.setToolTipText(path.getText());
        };
        picker.addActionListener(event -> refresh.run());
        refresh.run();
        Object[] message = {"Choose the installation to manage", picker, path};
        int result = JOptionPane.showConfirmDialog(null, message, PACK.installerTitle(),
            JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        return result == JOptionPane.OK_OPTION ? choices.get(picker.getSelectedIndex()) : null;
    }

    private static Optional<InstallationLocation> detectTLauncher(String os, Path standard, Path settings) {
        if (!Files.isRegularFile(settings)) return Optional.empty();
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(settings)) {
            properties.load(input);
            Path launcher = standard;
            String configured = properties.getProperty("minecraft.gamedir", "").strip();
            if (!configured.isEmpty()) {
                Path path = Path.of(configured);
                if (!path.isAbsolute()) return Optional.empty();
                launcher = path.normalize();
            }
            String selected = properties.getProperty("login.version.game", "").strip();
            Path game = detectGameFolder(launcher).toAbsolutePath().normalize();
            if (matchingProfile(launcher, selected)) {
                Path isolated = launcher.resolve("versions").resolve(selected);
                if (hasInstallRecord(isolated) || Files.isRegularFile(isolated.resolve(".mrpack-files.json")))
                    game = isolated;
            }
            return Optional.of(new InstallationLocation(os, "TLauncher", launcher, game));
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    private static Path detectGameFolder(Path launcher) {
        try {
            JsonObject profiles = object(launcher.resolve("launcher_profiles.json")).getAsJsonObject("profiles");
            if (profiles.has(PACK.id())) {
                JsonObject profile = profiles.getAsJsonObject(PACK.id());
                if (profile.has("gameDir")) {
                    Path path = Path.of(profile.get("gameDir").getAsString());
                    if (path.isAbsolute()) return path;
                }
            }
            return profiles.entrySet().stream().map(entry -> entry.getValue().getAsJsonObject())
                .filter(p -> p.has("gameDir") && p.has("lastVersionId")
                    && matchingProfile(launcher, p.get("lastVersionId").getAsString()))
                .sorted(Comparator.comparing((JsonObject p) -> p.has("lastUsed") ? p.get("lastUsed").getAsString() : "").reversed())
                .map(p -> Path.of(p.get("gameDir").getAsString()))
                .filter(Path::isAbsolute).findFirst().orElse(launcher);
        } catch (IOException | RuntimeException e) {
            return launcher;
        }
    }

    private static boolean matchingProfile(Path launcher, String version) {
        return !version.isBlank() && version.indexOf('/') < 0 && version.indexOf('\\') < 0
            && version.indexOf(':') < 0 && !version.equals(".") && !version.equals("..")
            && !loaderLibraries(launcher.resolve("versions").resolve(version).resolve(version + ".json")).isEmpty();
    }

    private static String loaderInstallMessage() {
        return "Install " + PACK.modLoader() + " " + PACK.modLoaderVersion() + " for Minecraft "
            + PACK.minecraftVersion() + " first. Launch it once in the detected game folder, then reopen this installer.";
    }

    private static LoaderEvidence loaderEvidence(Path game) {
        if (prismFolder(game)) return prismMatches(game) ? LoaderEvidence.INSTALLED_FILES : LoaderEvidence.MISSING;
        if (installedLoaderProfile(game).isPresent()) return LoaderEvidence.INSTALLED_FILES;
        if (latestLaunchMatches(game)) return LoaderEvidence.LAST_LAUNCH;
        return LoaderEvidence.MISSING;
    }

    private static boolean latestLaunchMatches(Path game) {
        HeaderIcon type = HeaderIcon.forLoader(PACK.modLoader());
        Path log = game.resolve("logs").resolve("latest.log");
        try (InputStream input = Files.newInputStream(log)) {
            String startup = new String(input.readNBytes(262_144), StandardCharsets.UTF_8);
            for (String line : startup.lines().toList()) {
                if (type == HeaderIcon.FABRIC || type == HeaderIcon.QUILT) {
                    var match = LOADER_START.matcher(line);
                    if (match.find())
                        return PACK.minecraftVersion().equals(match.group(1))
                            && type.name().equalsIgnoreCase(match.group(2))
                            && PACK.modLoaderVersion().equals(match.group(3));
                } else if ((type == HeaderIcon.FORGE || type == HeaderIcon.NEOFORGE)
                        && MODLAUNCHER_START.matcher(line).find()) {
                    String option = type == HeaderIcon.FORGE ? "--fml.forgeVersion" : "--fml.neoForgeVersion";
                    return PACK.minecraftVersion().equals(logArgument(line, "--fml.mcVersion"))
                        && PACK.modLoaderVersion().equals(logArgument(line, option));
                }
            }
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
        return false;
    }

    private static String logArgument(String line, String option) {
        var match = Pattern.compile("(?:\\[|,\\s*)" + Pattern.quote(option) + ",\\s*([^,\\]\\s]+)").matcher(line);
        return match.find() ? match.group(1) : "";
    }

    private static Optional<String> installedLoaderProfile(Path launcher) {
        try (var versions = Files.list(launcher.resolve("versions"))) {
            return versions.filter(Files::isDirectory)
                .sorted(Comparator.comparing(folder -> !folder.getFileName().toString().equals(PACK.loaderProfile())))
                .map(folder -> folder.getFileName().toString())
                .filter(id -> loaderLibraries(launcher.resolve("versions").resolve(id).resolve(id + ".json"))
                    .stream().anyMatch(library -> installedLoaderArtifact(launcher, library)))
                .findFirst();
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    private static List<JsonObject> loaderLibraries(Path file) {
        if (!Files.isRegularFile(file)) return List.of();
        try {
            JsonObject version = object(file);
            if (!PACK.minecraftVersion().equals(string(version, "inheritsFrom")) || !version.has("libraries"))
                return List.of();
            List<JsonObject> matches = new ArrayList<>();
            for (JsonElement library : version.getAsJsonArray("libraries")) {
                JsonObject entry = library.getAsJsonObject();
                if (matchesLoaderCoordinate(string(entry, "name"))) matches.add(entry);
            }
            return matches;
        } catch (IOException | RuntimeException ignored) {
            return List.of();
        }
    }

    private static boolean matchesLoaderCoordinate(String coordinate) {
        String[] parts = coordinate.split(":");
        if (parts.length < 3 || parts.length > 4
                || !Arrays.stream(parts).allMatch(part -> part.matches("[a-zA-Z0-9_+-][a-zA-Z0-9._+-]*")))
            return false;
        String artifact = parts[0] + ":" + parts[1];
        String version = PACK.modLoaderVersion();
        return switch (HeaderIcon.forLoader(PACK.modLoader())) {
            case FABRIC -> artifact.equals("net.fabricmc:fabric-loader") && parts[2].equals(version);
            case QUILT -> artifact.equals("org.quiltmc:quilt-loader") && parts[2].equals(version);
            case FORGE -> artifact.equals("net.minecraftforge:forge")
                && (parts[2].equals(version) || parts[2].equals(PACK.minecraftVersion() + "-" + version));
            case NEOFORGE -> artifact.equals("net.neoforged:neoforge") && parts[2].equals(version);
            default -> false;
        };
    }

    private static boolean installedLoaderArtifact(Path launcher, JsonObject library) {
        try {
            String[] coordinate = string(library, "name").split(":");
            String suffix = coordinate.length == 4 ? "-" + coordinate[3] : "";
            String path = coordinate[0].replace('.', '/') + "/" + coordinate[1] + "/" + coordinate[2]
                + "/" + coordinate[1] + "-" + coordinate[2] + suffix + ".jar";
            JsonObject downloads = library.getAsJsonObject("downloads");
            JsonObject artifact = downloads == null ? null : downloads.getAsJsonObject("artifact");
            String sha1 = "";
            if (artifact != null) {
                if (!string(artifact, "path").isBlank()) path = string(artifact, "path");
                sha1 = string(artifact, "sha1");
            }
            Path file = safePath(launcher.resolve("libraries"), path);
            if (!Files.isRegularFile(file)) return false;
            if (!sha1.isEmpty() && !sha1.equalsIgnoreCase(HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-1").digest(Files.readAllBytes(file))))) return false;
            try (ZipFile jar = new ZipFile(file.toFile())) {
                return switch (HeaderIcon.forLoader(PACK.modLoader())) {
                    case FABRIC -> validLoaderClass(jar, "net/fabricmc/loader/api/FabricLoader.class")
                        && embeddedLoaderVersion(jar, "fabric.mod.json", null, "fabricloader");
                    case QUILT -> validLoaderClass(jar, "org/quiltmc/loader/api/QuiltLoader.class")
                        && embeddedLoaderVersion(jar, "quilt.mod.json", "quilt_loader", "quilt_loader");
                    case FORGE -> validLoaderClass(jar, "net/minecraftforge/common/MinecraftForge.class") || !sha1.isEmpty();
                    case NEOFORGE -> validLoaderClass(jar, "net/neoforged/neoforge/common/NeoForge.class") || !sha1.isEmpty();
                    default -> false;
                };
            }
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            return false;
        }
    }

    private static boolean validLoaderClass(ZipFile jar, String name) throws IOException {
        ZipEntry entry = jar.getEntry(name);
        if (entry == null) return false;
        try (var input = new DataInputStream(jar.getInputStream(entry))) {
            return input.readInt() == 0xCAFEBABE;
        }
    }

    private static boolean embeddedLoaderVersion(ZipFile jar, String name, String section, String id) throws IOException {
        ZipEntry entry = jar.getEntry(name);
        if (entry == null) return false;
        try (var reader = new InputStreamReader(jar.getInputStream(entry), StandardCharsets.UTF_8)) {
            JsonObject metadata = JsonParser.parseReader(reader).getAsJsonObject();
            if (section != null) metadata = metadata.getAsJsonObject(section);
            return id.equals(string(metadata, "id")) && PACK.modLoaderVersion().equals(string(metadata, "version"));
        }
    }

    private static String string(JsonObject object, String key) {
        JsonElement element = object.get(key);
        return element == null || !element.isJsonPrimitive() ? "" : element.getAsString();
    }

    private static String readInstalledVersion(Path game) throws IOException {
        Path marker = safePath(game, VERSION_FILE);
        if (Files.isRegularFile(marker)) {
            String version = Files.readString(marker).strip();
            if (!version.matches("\\d+\\.\\d+\\.\\d+")) throw new IOException("Invalid version in " + marker);
            return version;
        }
        Path state = safePath(game, STATE);
        if (!Files.isRegularFile(state)) return null;
        JsonObject legacy = object(state);
        return legacy.has("version") ? legacy.get("version").getAsString() : null;
    }

    private static String installedVersionLabel(String installed) {
        if (installed == null) return "Installed version: Not installed";
        int comparison = compareVersion(installed, PACK.version());
        String status = comparison < 0 ? " (update available)" : comparison > 0 ? " (newer than this installer)" : " (up to date)";
        return "Installed version: " + installed + status;
    }

    private static Color installedVersionColor(String installed) {
        if (installed == null) return YELLOW;
        int comparison = compareVersion(installed, PACK.version());
        return comparison == 0 ? GREEN : comparison < 0 ? RED : INK;
    }

    private static Plan plan(Path game, Choices options) throws Exception {
        game = game.toAbsolutePath().normalize();
        if (loaderEvidence(game) == LoaderEvidence.MISSING) throw new IOException(loaderInstallMessage());
        if (Files.exists(game) && !Files.isDirectory(game)) throw new IOException("The game path must be a folder.");
        String version = PACK.version();
        JsonObject old = Files.exists(game.resolve(STATE)) ? object(game.resolve(STATE)) : new JsonObject();
        String installed = readInstalledVersion(game);
        if (old.has("version") && (installed == null
                || compareVersion(old.get("version").getAsString(), installed) > 0))
            installed = old.get("version").getAsString();
        if (installed != null && compareVersion(version, installed) < 0)
            throw new IOException("Pack " + installed + " is already installed. This bundle (" + version + ") is older.");
        Map<String, String> previous = managedFiles(old);

        Map<String, byte[]> files = new TreeMap<>();
        if (PACK.formatVersion() == 2) {
            try (ZipFile zip = new ZipFile(assets.toFile())) {
                readAssetFiles(zip, PACK.requiredFiles(), PACK.requiredMods(), null, files);
                readAssetFiles(zip, PACK.optionalFiles(), PACK.optionalMods(), options, files);
            }
        } else {
            readPack(PACK.baseArchive(), PACK.requiredMods(), null, files);
            readPack(PACK.optionalArchive(), PACK.optionalMods(), options, files);
        }
        files.keySet().removeAll(options.skippedConfigs());
        byte[] settings = files.remove("resource-pack-options.txt");
        byte[] bindings = files.remove("keybind-options.txt");
        if (settings != null || bindings != null) {
            String existing = Files.isRegularFile(game.resolve("options.txt"))
                ? Files.readString(game.resolve("options.txt")) : "";
            String updated = settings == null ? existing
                : resourceOptions(existing, new String(settings, StandardCharsets.UTF_8), files);
            if (bindings != null) {
                for (String line : new String(bindings, StandardCharsets.UTF_8).lines().toList()) {
                    if (line.startsWith("key_") && line.indexOf(':') > 4) updated = applyOptionLine(updated, line);
                }
            }
            if (!updated.equals(existing)) files.put("options.txt", updated.getBytes(StandardCharsets.UTF_8));
        }
        Map<String, Path> replacements = new TreeMap<>();
        List<String> report = new ArrayList<>();
        report.add("Pack " + (installed == null ? "not installed" : installed) + " -> " + version);
        report.add("Game folder: " + game);
        report.add("");
        Map<String, String> desired = new HashMap<>();
        for (var entry : files.entrySet()) {
            if (!isMod(entry.getKey())) continue;
            Mod mod = mod(entry.getValue());
            if (desired.put(mod.id(), entry.getKey()) != null) throw new IOException("Duplicate mod in pack: " + mod.id());
        }
        Path modFolder = game.resolve("mods");
        if (Files.isDirectory(modFolder)) try (var stream = Files.list(modFolder)) {
            for (Path jar : stream.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".jar")).sorted().toList()) {
                Mod mod;
                try { mod = mod(Files.readAllBytes(jar)); }
                catch (IOException | RuntimeException e) { continue; }
                String relative = "mods/" + jar.getFileName();
                if (PACK.shaderRequirements() != null && PACK.shaderRequirements().contains(mod.id()) && !desired.containsKey(mod.id()))
                    previous.remove(relative);
                String expected = desired.get(mod.id());
                if (expected != null && !expected.equals(relative)) {
                    if (files.containsKey(relative)) throw new IOException("Conflicting pack filename: " + relative);
                    replacements.put(relative, jar);
                    report.add("Back up and replace " + jar.getFileName());
                }
            }
        }
        for (var entry : files.entrySet()) {
            String name = entry.getKey();
            Path destination = safePath(game, name);
            if (!Files.exists(destination)) report.add("Add " + name);
            else if (!hash(entry.getValue()).equals(hash(Files.readAllBytes(destination)))) {
                if (isMod(name) && !ownedUnchanged(previous, name, destination)) {
                    replacements.put(name, destination);
                    report.add("Back up and replace " + name);
                } else if (canWrite(name, previous, destination, options.replaceConfigs())) report.add("Update " + name);
                else report.add("Keep existing " + name);
            } else if (isMod(name)) report.add("Already installed " + name);
        }
        for (String name : previous.keySet()) {
            if (!files.containsKey(name) && removeUnselected(name, options)
                && ownedUnchanged(previous, name, safePath(game, name)))
                report.add("Remove previously installed " + name);
        }
        return new Plan(game, version, options, files, previous, replacements, report);
    }

    private static InputStream asset(String name) throws IOException {
        ZipFile zip = new ZipFile(assets.toFile());
        ZipEntry entry = zip.getEntry(name);
        if (entry == null || entry.isDirectory()) {
            zip.close();
            throw new IOException("Missing " + name + " in " + assets.getFileName());
        }
        try {
            return new FilterInputStream(zip.getInputStream(entry)) {
                @Override public void close() throws IOException {
                    try { super.close(); } finally { zip.close(); }
                }
            };
        } catch (IOException | RuntimeException e) {
            zip.close();
            throw e;
        }
    }

    private static OptionalContent detectOptionalContent() throws IOException {
        boolean resources = false;
        boolean shaders = false;
        if (PACK.formatVersion() == 2) {
            try (ZipFile zip = new ZipFile(assets.toFile())) {
                for (String name : PACK.optionalFiles()) {
                    ZipEntry entry = zip.getEntry(name);
                    if (entry == null || entry.isDirectory()) continue;
                    resources |= name.startsWith("resourcepacks/");
                    shaders |= name.startsWith("shaderpacks/") && !name.endsWith(".txt");
                }
            }
            return new OptionalContent(resources, shaders);
        }
        if (PACK.optionalArchive() == null) return new OptionalContent(false, false);
        try (ZipInputStream zip = new ZipInputStream(asset(PACK.optionalArchive()))) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null && !(resources && shaders);) {
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                resources |= name.startsWith("resourcepacks/");
                shaders |= name.startsWith("shaderpacks/") && !name.endsWith(".txt");
            }
        }
        return new OptionalContent(resources, shaders);
    }

    private static void readAssetFiles(ZipFile zip, List<String> names, List<PackMod> mods,
                                       Choices options, Map<String, byte[]> files) throws IOException {
        Map<String, PackMod> expected = new HashMap<>();
        for (PackMod mod : mods)
            if (expected.put(mod.path(), mod) != null) throw new IOException("Duplicate mod in manifest: " + mod.path());
        for (String name : names) {
            if (!allowed(name)) throw new IOException("Invalid asset path in manifest: " + name);
            ZipEntry entry = zip.getEntry(name);
            if (entry == null || entry.isDirectory()) throw new IOException("Missing asset: " + name);
            PackMod listed = isMod(name) ? expected.remove(name) : null;
            if (isMod(name) && listed == null) throw new IOException("Unlisted mod in assets: " + name);
            if (options != null && !selected(name, options)) continue;
            try (InputStream input = zip.getInputStream(entry)) {
                byte[] data = input.readAllBytes();
                if (listed != null) {
                    Mod actual = mod(data);
                    if (!listed.id().equals(actual.id()) || !listed.version().equals(actual.version()))
                        throw new IOException("Mod does not match manifest: " + name);
                }
                if (files.putIfAbsent(name, data) != null) throw new IOException("Duplicate asset: " + name);
            }
        }
        if (!expected.isEmpty()) throw new IOException("Mods missing from assets: " + expected.keySet());
    }

    private static boolean hasInstallRecord(Path game) {
        return Files.isRegularFile(game.resolve(STATE), LinkOption.NOFOLLOW_LINKS);
    }

    private static void readPack(String filename, List<PackMod> mods, Choices options,
                                 Map<String, byte[]> files) throws IOException {
        if (filename == null && mods.isEmpty()) return;
        Map<String, PackMod> expected = new HashMap<>();
        for (PackMod mod : mods)
            if (expected.put(mod.path(), mod) != null) throw new IOException("Duplicate mod in manifest: " + mod.path());
        try (ZipInputStream zip = new ZipInputStream(asset(filename))) {
                for (ZipEntry entry; (entry = zip.getNextEntry()) != null;) {
                    String name = entry.getName();
                    if (entry.isDirectory() || !allowed(name)) continue;
                    PackMod listed = isMod(name) ? expected.remove(name) : null;
                    if (isMod(name) && listed == null) throw new IOException("Unlisted mod in pack: " + name);
                    if (options != null && !selected(name, options)) continue;
                    byte[] data = zip.readAllBytes();
                    if (listed != null) {
                        Mod actual = mod(data);
                        if (!listed.id().equals(actual.id()) || !listed.version().equals(actual.version()))
                            throw new IOException("Mod does not match manifest: " + name);
                    }
                    if (files.putIfAbsent(name, data) != null)
                        throw new IOException("Duplicate file in pack: " + name);
                }
        }
        if (!expected.isEmpty()) throw new IOException("Mods missing from " + filename + ": " + expected.keySet());
    }

    private static boolean allowed(String name) {
        return name.equals("resource-pack-options.txt") || name.equals("keybind-options.txt") || name.equals("diorama/config.json")
            || name.startsWith("mods/") || name.startsWith("config/")
            || name.startsWith("resourcepacks/") || name.startsWith("shaderpacks/");
    }

    // Display aliases must never affect file selection or removal.
    private static PackMod configDisplayMod(String path) {
        String stem = path.equals("diorama/config.json") ? "diorama"
            : path.split("/", 3)[1].split("\\.", 2)[0].toLowerCase(Locale.ROOT);
        String alias = switch (stem) {
            case "yacl" -> "yet_another_config_lib_v3";
            case "skinlayers" -> "skinlayers3d";
            case "emf_compat" -> "emf_compat_core";
            case "wanderingtraveler" -> "wanderingtraveler_monolith";
            case "punchy_sdl_keys" -> "punchy";
            default -> stem.replaceFirst("[-_](client|common|config|options|mixins|excluded|trees)$", "");
        };
        var groups = List.of(PACK.requiredMods(), PACK.optionalMods(), PACK.bundledDependencies());
        for (String key : List.of(stem, alias)) {
            for (var group : groups)
                for (PackMod mod : group)
                    if (key.equalsIgnoreCase(mod.id())) return mod;
            String normalized = key.replaceAll("[-_]", "");
            for (var group : groups)
                for (PackMod mod : group)
                    if (normalized.equalsIgnoreCase(mod.id().replaceAll("[-_]", ""))
                            || normalized.equalsIgnoreCase(mod.name().replaceAll("[^a-zA-Z0-9]", ""))) return mod;
        }
        return null;
    }

    private static String configOwner(String path) {
        if (path.equals("diorama/config.json")) return "diorama";
        String stem = path.split("/", 3)[1].split("\\.", 2)[0]
            .replaceFirst("[-_](client|common|config)$", "").replaceAll("[-_]", "");
        for (PackMod mod : PACK.optionalMods()) {
            if (stem.equalsIgnoreCase(mod.id().replaceAll("[-_]", ""))
                    || stem.equalsIgnoreCase(mod.name().replaceAll("[^a-zA-Z0-9]", ""))) return mod.id();
        }
        return "";
    }

    private static boolean selected(String name, Choices options) {
        if (options.extras() && !options.skippedMods().isEmpty()) {
            if (isMod(name)) {
                for (PackMod mod : PACK.optionalMods())
                    if (mod.path().equals(name)) return !options.skippedMods().contains(mod.id());
            }
            if (isConfig(name) && options.skippedMods().contains(configOwner(name))) return false;
            if (isConfig(name) && options.skippedMods().size() == PACK.optionalMods().size()
                    && !PACK.shaderFiles().contains(name) && !PACK.sharedVisualFiles().contains(name)) return false;
        }
        if (name.equals("keybind-options.txt")) return options.keybinds();
        if (name.startsWith("resourcepacks/") || name.equals("resource-pack-options.txt")) return options.resources();
        if (name.startsWith("shaderpacks/")) return options.shaders();
        if (PACK.sharedVisualFiles().contains(name)) return options.shaders() || options.extras();
        if (PACK.shaderFiles().contains(name)) return options.shaders();
        if (PACK.resourceFiles().contains(name)) return options.resources() || options.extras();
        return options.extras();
    }

    private static String resourceOptions(String existing, String preset, Map<String, byte[]> files) {
        Set<String> selectedMods = new HashSet<>();
        for (List<PackMod> group : List.of(PACK.requiredMods(), PACK.optionalMods())) {
            for (PackMod mod : group) {
                if (files.containsKey(mod.path())) selectedMods.add(mod.id());
            }
        }
        String result = existing;
        for (String line : preset.lines().toList()) {
            if (!line.startsWith("resourcePacks:") && !line.startsWith("incompatibleResourcePacks:")) continue;
            String key = line.substring(0, line.indexOf(':') + 1);
            String value = line.substring(key.length());
            if (key.equals("resourcePacks:")) {
                JsonArray selected = new JsonArray();
                for (JsonElement element : JsonParser.parseString(value).getAsJsonArray()) {
                    String id = element.getAsString();
                    String mod = id.split(":", 2)[0];
                    if (id.equals("vanilla") || id.startsWith("file/")
                            || selectedMods.contains(mod))
                        selected.add(id);
                }
                value = selected.toString();
            }
            result = applyOptionLine(result, key + value);
        }
        return result;
    }

    private static String applyOptionLine(String existing, String line) {
        String key = line.substring(0, line.indexOf(':') + 1);
        var current = Pattern.compile("(?m)^" + Pattern.quote(key) + "[^\\r\\n]*").matcher(existing);
        if (current.find()) return current.replaceAll(java.util.regex.Matcher.quoteReplacement(line));
        String newline = existing.contains("\r\n") ? "\r\n" : "\n";
        if (!existing.isEmpty() && !existing.endsWith("\n") && !existing.endsWith("\r")) existing += newline;
        return existing + line + newline;
    }

    private static void install(Plan plan) throws Exception {
        if (loaderEvidence(plan.game()) == LoaderEvidence.MISSING) throw new IOException(loaderInstallMessage());
        Path game = plan.game();
        JsonObject before = Files.isRegularFile(game.resolve(STATE)) ? object(game.resolve(STATE)) : new JsonObject();
        Map<String, String> knownConfigs = configHashes(null);
        JsonObject backups = before.has("backups") ? before.getAsJsonObject("backups") : new JsonObject();
        Path backup = game.resolve("tritons-pack-backup").resolve(Long.toString(System.currentTimeMillis()));
        for (var replacement : plan.replacements().entrySet()) {
            Path source = replacement.getValue();
            if (!Files.isRegularFile(source)) throw new IOException("The mods folder changed after review. Run the installer again.");
            Path destination = safePath(backup, replacement.getKey());
            Files.createDirectories(destination.getParent());
            Files.move(source, destination);
            if (!plan.previous().containsKey(replacement.getKey()) && !backups.has(replacement.getKey()))
                backups.addProperty(replacement.getKey(), game.relativize(destination).toString().replace('\\', '/'));
        }
        Map<String, String> updated = new TreeMap<>();
        for (var entry : plan.files().entrySet()) {
            String name = entry.getKey();
            Path path = safePath(game, name);
            String desired = hash(entry.getValue());
            if (canWrite(name, plan.previous(), path, plan.choices().replaceConfigs())) {
                if (!Files.exists(path) || !desired.equals(hash(Files.readAllBytes(path)))) write(path, entry.getValue());
                if (!name.equals("options.txt")) updated.put(name, desired);
            } else if (plan.previous().containsKey(name)) updated.put(name, plan.previous().get(name));
        }
        for (String name : plan.previous().keySet()) {
            if (!plan.files().containsKey(name)) {
                if (removeUnselected(name, plan.choices())) {
                    Path path = safePath(game, name);
                    if (ownedUnchanged(plan.previous(), name, path)) Files.delete(path);
                } else {
                    updated.put(name, plan.previous().get(name));
                }
            }
        }
        JsonObject state = new JsonObject();
        state.addProperty("version", plan.version());
        state.add("files", JSON.toJsonTree(updated));
        state.add("knownConfigs", JSON.toJsonTree(knownConfigs));
        state.add("backups", backups);
        if (plan.choices().resources() && plan.files().containsKey("options.txt")) {
            JsonObject optionLines = new JsonObject();
            new String(plan.files().get("options.txt"), StandardCharsets.UTF_8).lines()
                .filter(s -> s.startsWith("resourcePacks:") || s.startsWith("incompatibleResourcePacks:"))
                .forEach(s -> optionLines.addProperty(s.substring(0, s.indexOf(':') + 1), s));
            state.add("optionLines", optionLines);
        } else if (Files.isRegularFile(game.resolve(STATE))) {
            JsonElement oldOptions = object(game.resolve(STATE)).get("optionLines");
            if (oldOptions != null) state.add("optionLines", oldOptions);
        }
        write(safePath(game, VERSION_FILE), (plan.version() + "\n").getBytes(StandardCharsets.UTF_8));
        write(game.resolve(STATE), JSON.toJson(state).getBytes(StandardCharsets.UTF_8));
    }

    private static Removal planRemoval(Path game, Path launcher, boolean removeEdits) throws Exception {
        game = game.toAbsolutePath().normalize();
        launcher = launcher.toAbsolutePath().normalize();
        if (!Files.isRegularFile(game.resolve(STATE)))
            throw new IOException("This game folder has no install record for " + PACK.name() + ".");
        JsonObject state = object(game.resolve(STATE));
        Map<String, String> previous = new TreeMap<>();
        state.getAsJsonObject("files").entrySet().forEach(e -> previous.put(e.getKey(), e.getValue().getAsString()));
        List<String> files = new ArrayList<>();
        List<String> report = new ArrayList<>();
        report.add("Remove pack " + state.get("version").getAsString() + " from " + game);
        report.add("");
        for (String name : previous.keySet()) {
            if (!allowed(name) || name.equals("resource-pack-options.txt") || name.equals("keybind-options.txt"))
                throw new IOException("Invalid managed file in install record: " + name);
            Path path = safePath(game, name);
            if (ownedUnchanged(previous, name, path) || removeEdits && isConfig(name) && Files.isRegularFile(path)) {
                files.add(name);
                report.add("Remove " + name);
            } else if (Files.exists(path)) report.add("Keep modified " + name);
        }
        Map<String, String> restores = new TreeMap<>();
        if (state.has("backups")) for (var entry : state.getAsJsonObject("backups").entrySet()) {
            String name = entry.getKey();
            String source = entry.getValue().getAsString();
            if (!isMod(name) || !source.startsWith("tritons-pack-backup/"))
                throw new IOException("Invalid backup entry: " + name);
            if (Files.isRegularFile(safePath(game, source)) && (files.contains(name) || !Files.exists(safePath(game, name)))) {
                restores.put(name, source);
                report.add("Restore " + name);
            }
        }
        return new Removal(game, launcher, files, restores, report);
    }

    private static void uninstall(Removal removal) throws IOException {
        Path game = removal.game();
        Path statePath = game.resolve(STATE);
        JsonObject state = object(statePath);
        for (String name : removal.files()) Files.deleteIfExists(safePath(game, name));
        for (var entry : removal.restores().entrySet()) {
            Files.move(safePath(game, entry.getValue()), safePath(game, entry.getKey()));
        }
        Path options = game.resolve("options.txt");
        if (state.has("optionLines") && Files.isRegularFile(options)) {
            String original = Files.readString(options);
            var remaining = new ArrayList<String>();
            for (String line : original.lines().toList()) {
                if (!line.startsWith("resourcePacks:")) {
                    remaining.add(line);
                    continue;
                }
                JsonArray enabled = new JsonArray();
                for (JsonElement element : JsonParser.parseString(line.substring("resourcePacks:".length())).getAsJsonArray()) {
                    String id = element.getAsString();
                    if (!id.startsWith("file/") || !removal.files().contains("resourcepacks/" + id.substring(5)))
                        enabled.add(id);
                }
                remaining.add("resourcePacks:" + enabled);
            }
            String updated = String.join("\n", remaining) + "\n";
            if (!original.equals(updated)) write(options, updated.getBytes(StandardCharsets.UTF_8));
        }
        removeLegacyProfile(removal.launcher(), game);
        Path marker = safePath(game, VERSION_FILE);
        if (Files.isRegularFile(marker) && Files.readString(marker).strip().equals(state.get("version").getAsString()))
            Files.delete(marker);
        Files.delete(statePath);
    }

    private static void removeLegacyProfile(Path launcher, Path game) throws IOException {
        Path profiles = launcher.resolve("launcher_profiles.json");
        if (!Files.isRegularFile(profiles)) return;
        JsonObject all;
        JsonObject entries;
        try {
            all = object(profiles);
            entries = all.getAsJsonObject("profiles");
            if (entries == null || !entries.has(PACK.id())) return;
            JsonObject profile = entries.getAsJsonObject(PACK.id());
            if (!game.toString().equals(string(profile, "gameDir"))
                    || !PACK.name().equals(string(profile, "name"))
                    || !"custom".equals(string(profile, "type"))) return;
        } catch (IOException | RuntimeException e) {
            return;
        }
        entries.remove(PACK.id());
        write(profiles, JSON.toJson(all).getBytes(StandardCharsets.UTF_8));
    }

    private static boolean removeUnselected(String name, Choices options) {
        if (options.skippedConfigs().contains(name)) return false;
        return !isConfig(name) || options.replaceConfigs()
            || (PACK.formatVersion() >= 2 && !PACK.requiredFiles().contains(name) && !PACK.optionalFiles().contains(name));
    }

    private static boolean canWrite(String name, Map<String, String> previous, Path path, boolean replaceConfigs) throws Exception {
        return !Files.exists(path) || name.equals("options.txt")
            || (isConfig(name) ? replaceConfigs : ownedUnchanged(previous, name, path));
    }

    private static Map<String, String> managedFiles(JsonObject old) {
        Map<String, String> previous = new TreeMap<>();
        if (old.has("files")) old.getAsJsonObject("files").entrySet().forEach(e -> previous.put(e.getKey(), e.getValue().getAsString()));
        return previous;
    }

    private static boolean ownedUnchanged(Map<String, String> previous, String name, Path path) throws IOException {
        return previous.containsKey(name) && Files.isRegularFile(path)
            && previous.get(name).equals(hash(Files.readAllBytes(path)));
    }

    private static Path safePath(Path root, String name) throws IOException {
        Path path = root.resolve(name).normalize();
        if (!path.startsWith(root) || path.equals(root) || !root.relativize(path).toString().replace('\\', '/').equals(name))
            throw new IOException("Unsafe pack path: " + name);
        for (Path current = path; !current.equals(root); current = current.getParent()) {
            if (Files.isSymbolicLink(current)) throw new IOException("Symbolic link inside game folder: " + current);
        }
        return path;
    }

    private static Mod mod(byte[] jar) throws IOException {
        Map<String, byte[]> nested = new HashMap<>();
        JsonObject meta = null;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(jar))) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null;) {
                String name = entry.getName();
                if (name.equals("fabric.mod.json"))
                    meta = JsonParser.parseString(new String(zip.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
                else if (name.endsWith(".jar")) nested.put(name, zip.readAllBytes());
            }
        }
        if (meta == null) throw new IOException("Missing Fabric mod metadata.");
        String id = meta.get("id").getAsString();
        String nameLabel = meta.has("name") ? meta.get("name").getAsString() : id;
        String version = meta.get("version").getAsString();
        Set<String> provides = new HashSet<>(Set.of(id));
        Set<String> needs = new HashSet<>();
        List<Mod> embedded = new ArrayList<>();
        if (meta.has("provides")) meta.getAsJsonArray("provides").forEach(e -> provides.add(e.getAsString()));
        if (meta.has("depends")) needs.addAll(meta.getAsJsonObject("depends").keySet());
        if (meta.has("jars")) for (JsonElement entry : meta.getAsJsonArray("jars")) {
            String name = entry.getAsJsonObject().get("file").getAsString();
            if (!nested.containsKey(name)) throw new IOException("Missing embedded mod " + name);
            Mod sub = mod(nested.get(name));
            embedded.add(sub);
            provides.addAll(sub.provides());
            needs.addAll(sub.needs());
        }
        JsonElement description = meta.get("description");
        String summary = description != null && description.isJsonPrimitive()
            ? description.getAsString().strip().replaceAll("\\s+", " ") : "";
        return new Mod(id, nameLabel, version, summary, provides, needs, embedded);
    }

    private static boolean isMod(String name) { return name.startsWith("mods/") && name.endsWith(".jar"); }
    private static boolean isConfig(String name) { return name.startsWith("config/") || name.equals("diorama/config.json"); }
    private static JsonObject object(Path path) throws IOException {
        try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            return JsonParser.parseReader(reader).getAsJsonObject();
        }
    }
    private static String hash(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
    private static int compareVersion(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        for (int i = 0; i < 3; i++) {
            int diff = Integer.compare(Integer.parseInt(x[i]), Integer.parseInt(y[i]));
            if (diff != 0) return diff;
        }
        return 0;
    }
    private static void write(Path path, byte[] bytes) throws IOException {
        Files.createDirectories(path.getParent());
        Path pending = Files.createTempFile(path.getParent(), ".tritons-", ".tmp");
        try {
            Files.write(pending, bytes);
            try { Files.move(pending, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(pending, path, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(pending); }
    }
}
