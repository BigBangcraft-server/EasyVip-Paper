package br.com.pedrodalben.easyvip.webstore;

import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ShopMessages {
    private static final String FILE = "shop_messages.yml";
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([a-z_]+)}");
    private static final YamlConfiguration DEFAULTS = defaults();
    private static volatile YamlConfiguration current = DEFAULTS;

    private ShopMessages() {}

    private static YamlConfiguration defaults() {
        var configuration = new YamlConfiguration();
        try (var reader = new InputStreamReader(Objects.requireNonNull(ShopMessages.class.getResourceAsStream("/" + FILE)), StandardCharsets.UTF_8)) {
            configuration.load(reader);
            return configuration;
        } catch (IOException | InvalidConfigurationException error) {
            throw new IllegalStateException(FILE, error);
        }
    }

    public static void load(Path directory) throws IOException {
        Path file = directory.resolve(FILE);
        if (!Files.exists(file)) {
            try (var input = Objects.requireNonNull(ShopMessages.class.getResourceAsStream("/" + FILE))) {
                Files.copy(input, file);
            }
        }
        var configuration = new YamlConfiguration();
        try (var reader = Files.newBufferedReader(file)) {
            configuration.load(reader);
            configuration.setDefaults(DEFAULTS);
            current = configuration;
        } catch (InvalidConfigurationException error) {
            throw new IOException(FILE + ": " + error.getMessage(), error);
        }
    }

    public static String message(String key, Object... variables) {
        String template = current.getString(key);
        if (template == null) template = current.getString("errors.unknown", "");
        if (variables.length == 0) return template;
        var values = new HashMap<String, String>();
        for (int i = 0; i < variables.length; i += 2) {
            values.put((String) variables[i], String.valueOf(variables[i + 1]));
        }
        return PLACEHOLDER.matcher(template).replaceAll(match ->
                Matcher.quoteReplacement(values.getOrDefault(match.group(1), match.group())));
    }
}
