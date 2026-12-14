package io.github.warleysr.autopix;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import com.zaxxer.hikari.HikariConfig;
import org.bukkit.OfflinePlayer;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

final class TestPluginSupport {

    private TestPluginSupport() {
    }

    static void initSqlitePool(File dbFile) throws Exception {
        HikariConfig cfg = new HikariConfig();
        cfg.setPoolName("BetterAutoPix-Test-SQLite");
        cfg.setDriverClassName("org.sqlite.JDBC");
        cfg.setJdbcUrl("jdbc:sqlite:" + dbFile.getAbsolutePath());
        cfg.setMaximumPoolSize(1);
        cfg.setMinimumIdle(0);
        cfg.setConnectionTestQuery("SELECT 1");
        cfg.setConnectionInitSql("PRAGMA journal_mode=WAL; PRAGMA foreign_keys=ON; PRAGMA busy_timeout = 5000;");
        OrderManager.initializePool(cfg, "sqlite");
    }

    static final class CapturingLogHandler extends Handler {
        final List<String> messages = new CopyOnWriteArrayList<>();

        @Override
        public void publish(LogRecord record) {
            if (record != null && record.getMessage() != null) {
                messages.add(record.getMessage());
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }

    static class StubAutoPix extends AutoPix {
        private FileConfiguration testConfig;
        private Logger testLogger;

        @Override
        public FileConfiguration getConfig() {
            return testConfig;
        }

        @Override
        public Logger getLogger() {
            return testLogger;
        }
    }

    static AutoPix createStubPlugin(YamlConfiguration config, File dataFolder, boolean enabled, Logger logger)
            throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafeField = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafeField.setAccessible(true);
        Object unsafe = theUnsafeField.get(null);
        StubAutoPix plugin = (StubAutoPix) unsafeClass
                .getMethod("allocateInstance", Class.class)
                .invoke(unsafe, StubAutoPix.class);

        plugin.testConfig = config != null ? config : new YamlConfiguration();
        plugin.testLogger = logger != null ? logger : Logger.getLogger("BetterAutoPix-Test");

        Field enabledField = JavaPlugin.class.getDeclaredField("isEnabled");
        enabledField.setAccessible(true);
        enabledField.setBoolean(plugin, enabled);

        Field configField = JavaPlugin.class.getDeclaredField("newConfig");
        configField.setAccessible(true);
        configField.set(plugin, plugin.testConfig);

        Field loggerField = JavaPlugin.class.getDeclaredField("logger");
        loggerField.setAccessible(true);
        loggerField.set(plugin, plugin.testLogger);

        Field dataFolderField = JavaPlugin.class.getDeclaredField("dataFolder");
        dataFolderField.setAccessible(true);
        dataFolderField.set(plugin, dataFolder);

        return plugin;
    }

    static void setStaticPluginInstance(AutoPix plugin) throws Exception {
        Field instanceField = AutoPix.class.getDeclaredField("instance");
        instanceField.setAccessible(true);
        instanceField.set(null, plugin);
    }

    static Player createOnlinePlayerProxy(UUID uuid, String name) {
        return (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(),
                new Class<?>[]{Player.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getUniqueId":
                            return uuid;
                        case "getName":
                            return name;
                        case "isOnline":
                            return true;
                        case "equals":
                            return proxy == args[0];
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "toString":
                            return "PlayerProxy[" + name + "]";
                        default:
                            return defaultValue(method.getReturnType());
                    }
                });
    }

    static OfflinePlayer createOfflinePlayerProxy(UUID uuid, String name) {
        return (OfflinePlayer) Proxy.newProxyInstance(
                OfflinePlayer.class.getClassLoader(),
                new Class<?>[]{OfflinePlayer.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getUniqueId":
                            return uuid;
                        case "getName":
                            return name;
                        case "isOnline":
                            return false;
                        default:
                            return defaultValue(method.getReturnType());
                    }
                });
    }

    private static Object defaultValue(Class<?> returnType) {
        if (!returnType.isPrimitive()) return null;
        if (returnType == boolean.class) return false;
        if (returnType == int.class) return 0;
        if (returnType == long.class) return 0L;
        if (returnType == double.class) return 0.0d;
        if (returnType == float.class) return 0.0f;
        if (returnType == short.class) return (short) 0;
        if (returnType == byte.class) return (byte) 0;
        if (returnType == char.class) return '\0';
        return null;
    }
}
