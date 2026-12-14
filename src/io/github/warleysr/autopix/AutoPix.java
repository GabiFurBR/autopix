package io.github.warleysr.autopix;

import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.bukkit.Bukkit;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;

import io.github.warleysr.autopix.cart.CartManager;
import io.github.warleysr.autopix.catalog.CatalogManager;
import io.github.warleysr.autopix.commands.APMenuCommand;
import io.github.warleysr.autopix.commands.AutoPixCommand;
import io.github.warleysr.autopix.expansion.AutoPixExpansion;
import io.github.warleysr.autopix.inventory.InventoryListener;
import io.github.warleysr.autopix.inventory.InventoryManager;
import io.github.warleysr.autopix.mercadopago.WebhookHttpServer;
import io.github.warleysr.autopix.subscription.SubscriptionManager;

public class AutoPix extends JavaPlugin {

    private static String PIX_KEY;
    private static String PIX_NAME;
    private static ScheduledTask VALIDATE_TASK, MAPS_TASK, HOLOGRAM_TASK, SUBSCRIPTION_TASK;
    private static AutoPix instance;
    private static final AtomicBoolean INITIAL_RECOVERY_DONE = new AtomicBoolean(false);

    @Override
    public void onEnable() {
        instance = this;
        INITIAL_RECOVERY_DONE.set(false);
        saveDefaultConfig();
        if (!reloadPlugin()) return;

        AutoPixCommand autoPixCommand = new AutoPixCommand();
        PluginCommand apCmd = getCommand("autopix");
        if (apCmd != null) {
            apCmd.setExecutor(autoPixCommand);
            apCmd.setTabCompleter(autoPixCommand);
        }

        PluginCommand menuCmd = getCommand("autopixmenu");
        if (menuCmd != null) {
            menuCmd.setExecutor(new APMenuCommand());
        }

        Bukkit.getPluginManager().registerEvents(new InventoryListener(), this);

        if (Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) {
            new AutoPixExpansion().register();
        }
    }

    @Override
    public void onDisable() {
        OrderManager.setShuttingDown(true);
        OrderManager.setDatabaseReady(false);
        WebhookHttpServer.stop();
        cancelTask(VALIDATE_TASK);
        cancelTask(MAPS_TASK);
        cancelTask(HOLOGRAM_TASK);
        cancelTask(SUBSCRIPTION_TASK);
        VALIDATE_TASK = null;
        MAPS_TASK = null;
        HOLOGRAM_TASK = null;
        SUBSCRIPTION_TASK = null;
        CartManager.clearAll();
        FoliaScheduler.cancelAll(this);
        OrderManager.shutdown();
        instance = null;
    }

    private static void cancelTask(ScheduledTask task) {
        FoliaScheduler.cancelTask(task);
    }

    public static AutoPix getInstance() {
        return instance;
    }

    public static String getPixKey() {
        return PIX_KEY;
    }

    public static String getPixName() {
        return PIX_NAME;
    }

    public static boolean reloadPlugin() {
        AutoPix plugin = getInstance();
        if (plugin == null) return false;
        plugin.reloadConfig();

        PIX_KEY = plugin.getConfig().getString("pix.chave");
        PIX_NAME = plugin.getConfig().getString("pix.nome");
        MSG.loadMessages(plugin);
        SoundManager.loadSounds(plugin);
        OrderManager.syncOnlinePlayersFromServer();
        InventoryManager.createMenuInventory(plugin);
        CatalogManager.load(plugin);

        OrderManager.setDatabaseReady(false);

        Runnable dbInitTask = () -> {
            try {
                if (!OrderManager.startOrderManager(plugin)) {
                    FoliaScheduler.runGlobal(plugin, () -> plugin.setEnabled(false));
                    return;
                }
            } catch (SQLException exception) {
                String safeError = redactSensitive(exception.getMessage());
                FoliaScheduler.runGlobal(plugin, () -> {
                    Bukkit.getConsoleSender().sendMessage(MSG.getMessage("erro-sql")
                            .replace("{mensagem}", safeError));
                    plugin.setEnabled(false);
                });
                return;
            }

            if (INITIAL_RECOVERY_DONE.compareAndSet(false, true)) {
                OrderManager.recoverPendingDeliveries(plugin);
            }

            FoliaScheduler.runGlobal(plugin, () -> {
                if (!plugin.isEnabled()) return;
                WebhookHttpServer.start(plugin);
                scheduleBackgroundTasks(plugin);
            });
        };

        if (FoliaScheduler.isServerTickThread()) {
            FoliaScheduler.runAsync(plugin, dbInitTask);
        } else {
            dbInitTask.run();
        }

        return true;
    }

    private static void scheduleBackgroundTasks(AutoPix plugin) {
        if (plugin.getConfig().getBoolean("automatico.ativado")) {
            cancelTask(VALIDATE_TASK);
            int interval = Math.max(5, plugin.getConfig().getInt("automatico.intervalo", 10));
            VALIDATE_TASK = FoliaScheduler.runAsyncTimerSeconds(
                    plugin, () -> OrderManager.validatePendings(plugin), interval, interval);
        } else {
            cancelTask(VALIDATE_TASK);
            VALIDATE_TASK = null;
        }

        cancelTask(MAPS_TASK);
        int remInterval = Math.max(10, plugin.getConfig().getInt("mapa.intervalo", 60));
        MAPS_TASK = FoliaScheduler.runAsyncTimerSeconds(
                plugin, () -> OrderManager.processOrderExpirations(plugin), remInterval, remInterval);

        cancelTask(HOLOGRAM_TASK);
        int holoInterval = Math.max(5, plugin.getConfig().getInt("tempos.holograma", 30));
        int topLimit = Math.max(1, Math.min(100, plugin.getConfig().getInt("top-doadores", 5)));
        HOLOGRAM_TASK = FoliaScheduler.runAsyncTimerSeconds(plugin, () -> {
            if (!OrderManager.isDatabaseReady() || OrderManager.isShuttingDown()) {
                return;
            }
            OrderManager.refreshStatsCacheNow(topLimit);
        }, 0L, holoInterval);

        cancelTask(SUBSCRIPTION_TASK);
        SUBSCRIPTION_TASK = FoliaScheduler.runAsyncTimerSeconds(plugin, () -> {
            if (OrderManager.isDatabaseReady() && !OrderManager.isShuttingDown()) {
                SubscriptionManager.processDueSubscriptions();
            }
        }, 30L, 60L);
    }

    private static String redactSensitive(String text) {
        if (text == null || text.isEmpty()) {
            return "erro desconhecido";
        }
        return text
                .replaceAll("(?i)(jdbc:(?:postgresql|mysql)://)([^/@\\s]+):([^@\\s]+)@", "$1$2:[REDACTED]@")
                .replaceAll("(?i)(password|pass|token|secret)=([^&;\\s]+)", "$1=[REDACTED]")
                .replaceAll("Bearer\\s+\\S+", "Bearer [REDACTED]")
                .replaceAll("npg_\\S+", "npg_[REDACTED]");
    }
}
