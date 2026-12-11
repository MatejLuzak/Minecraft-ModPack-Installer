package triton.packlabel;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.screens.TitleScreen;

public final class PackLabel implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        String label = PackRelease.NAME + " v" + installedVersion();
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            if (screen instanceof TitleScreen) {
                ScreenEvents.afterExtract(screen).register((title, graphics, mouseX, mouseY, delta) ->
                    graphics.text(client.font, label, 3, title.height - 22, 0xFF8EEADD, true));
            }
        });
    }

    private static String installedVersion() {
        Path marker = FabricLoader.getInstance().getGameDir().resolve(PackRelease.ID + "-version.txt");
        try {
            String version = Files.readString(marker).strip();
            if (version.matches("[0-9][0-9A-Za-z.+-]{0,63}")) {
                return version;
            }
        } catch (IOException ignored) {
            // Standalone ZIP installs can use the version bundled with this mod.
        }
        return PackRelease.VERSION;
    }
}
