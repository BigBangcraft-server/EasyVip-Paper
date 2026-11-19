package br.com.pedrodalben.easyvip.command;

import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ShopCommandsTest {
    @Test
    void requiresBothBungeeForwardingAndTheProxyGuard() {
        Server server = mock(Server.class);
        Server.Spigot spigot = mock(Server.Spigot.class);
        PluginManager plugins = mock(PluginManager.class);
        Player player = mock(Player.class);
        YamlConfiguration config = new YamlConfiguration();
        when(player.isOnline()).thenReturn(true);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(server.spigot()).thenReturn(spigot);
        when(spigot.getConfig()).thenReturn(config);
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getServer).thenReturn(server);
            bukkit.when(Bukkit::getPluginManager).thenReturn(plugins);
            assertNull(ShopCommands.authentication(player));
            config.set("settings.bungeecord", true);
            assertNull(ShopCommands.authentication(player));
            when(plugins.isPluginEnabled("BungeeGuard")).thenReturn(true);
            assertEquals("proxy", ShopCommands.authentication(player));
            config.set("settings.bungeecord", false);
            assertNull(ShopCommands.authentication(player));
            bukkit.when(Bukkit::getOnlineMode).thenReturn(true);
            assertEquals("official", ShopCommands.authentication(player));
            when(player.isOnline()).thenReturn(false);
            assertNull(ShopCommands.authentication(player));
        }
    }
}
