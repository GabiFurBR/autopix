package io.github.warleysr.autopix;

import java.util.concurrent.TimeUnit;

import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.Plugin;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;

/**
 * Unified scheduler facade built on Paper's regionized scheduler APIs
 * ({@code AsyncScheduler}, {@code GlobalRegionScheduler}, and {@code EntityScheduler})
 * so BetterAutoPix runs natively on both Paper/Purpur (1.21.4+) and Folia (1.21+)
 * without invoking the legacy {@code BukkitScheduler}.
 */
public final class FoliaScheduler {

    private static final boolean FOLIA_DETECTED = detectFolia();

    private FoliaScheduler() {
    }

    private static boolean detectFolia() {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            return true;
        } catch (ClassNotFoundException ignored) {
            return false;
        }
    }

    public static boolean isFolia() {
        return FOLIA_DETECTED;
    }

    /**
     * Returns {@code true} if the calling thread is a Paper primary thread,
     * a Folia global tick thread, or a Folia region tick thread.
     * Used to block synchronous JDBC/HTTP I/O on tick threads and allow
     * synchronous Bukkit event/API calls on valid tick threads.
     */
    public static boolean isServerTickThread() {
        if (Bukkit.getServer() == null) {
            return false;
        }
        try {
            if (Bukkit.isGlobalTickThread()) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (Bukkit.isPrimaryThread()) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        return isTickThreadClass(Thread.currentThread());
    }

    public static boolean isGlobalTickThread() {
        if (Bukkit.getServer() == null) {
            return false;
        }
        try {
            if (Bukkit.isGlobalTickThread()) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        if (!FOLIA_DETECTED) {
            try {
                return Bukkit.isPrimaryThread();
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    public static boolean isOwnedByCurrentRegion(Entity entity) {
        if (entity == null || Bukkit.getServer() == null) {
            return false;
        }
        try {
            return Bukkit.isOwnedByCurrentRegion(entity);
        } catch (Throwable ignored) {
            return !FOLIA_DETECTED && isGlobalTickThread();
        }
    }

    private static boolean isTickThreadClass(Thread thread) {
        if (thread == null) return false;
        Class<?> cls = thread.getClass();
        while (cls != null && cls != Object.class) {
            String simpleName = cls.getSimpleName();
            if ("TickThread".equals(simpleName) || "TickRegionThread".equals(simpleName)) {
                return true;
            }
            cls = cls.getSuperclass();
        }
        return false;
    }

    public static ScheduledTask runAsync(Plugin plugin, Runnable task) {
        if (task == null) return null;
        if (Bukkit.getServer() == null) {
            task.run();
            return null;
        }
        if (plugin == null || !plugin.isEnabled()) {
            return null;
        }
        return Bukkit.getAsyncScheduler().runNow(plugin, scheduledTask -> task.run());
    }

    public static ScheduledTask runAsyncDelayedTicks(Plugin plugin, Runnable task, long delayTicks) {
        if (task == null) return null;
        if (Bukkit.getServer() == null) {
            task.run();
            return null;
        }
        if (plugin == null || !plugin.isEnabled()) {
            return null;
        }
        long delayMs = Math.max(50L, delayTicks * 50L);
        return Bukkit.getAsyncScheduler().runDelayed(
                plugin, scheduledTask -> task.run(), delayMs, TimeUnit.MILLISECONDS);
    }

    public static ScheduledTask runAsyncTimerSeconds(Plugin plugin, Runnable task,
                                                     long initialDelaySeconds, long periodSeconds) {
        if (task == null || plugin == null || !plugin.isEnabled() || Bukkit.getServer() == null) {
            return null;
        }
        long safeInitial = Math.max(0L, initialDelaySeconds);
        long safePeriod = Math.max(1L, periodSeconds);
        return Bukkit.getAsyncScheduler().runAtFixedRate(
                plugin, scheduledTask -> task.run(), safeInitial, safePeriod, TimeUnit.SECONDS);
    }

    public static ScheduledTask runGlobal(Plugin plugin, Runnable task) {
        if (task == null) return null;
        if (Bukkit.getServer() == null) {
            task.run();
            return null;
        }
        if (plugin == null || !plugin.isEnabled()) {
            return null;
        }
        return Bukkit.getGlobalRegionScheduler().run(plugin, scheduledTask -> task.run());
    }

    public static void runGlobalNowOrSchedule(Plugin plugin, Runnable task) {
        if (task == null) return;
        if (Bukkit.getServer() == null || isGlobalTickThread()) {
            task.run();
            return;
        }
        runGlobal(plugin, task);
    }

    public static ScheduledTask runForEntity(Plugin plugin, Entity entity, Runnable task) {
        return runForEntity(plugin, entity, task, null);
    }

    public static ScheduledTask runForEntity(Plugin plugin, Entity entity, Runnable task, Runnable retired) {
        if (task == null || entity == null) {
            if (retired != null) retired.run();
            return null;
        }
        if (Bukkit.getServer() == null) {
            task.run();
            return null;
        }
        if (plugin == null || !plugin.isEnabled()) {
            if (retired != null) retired.run();
            return null;
        }
        ScheduledTask scheduled = entity.getScheduler().run(plugin, st -> task.run(), retired);
        if (scheduled == null && retired != null) {
            retired.run();
        }
        return scheduled;
    }

    public static void runForEntityNowOrSchedule(Plugin plugin, Entity entity, Runnable task) {
        if (task == null || entity == null) return;
        if (Bukkit.getServer() == null || isOwnedByCurrentRegion(entity)) {
            task.run();
            return;
        }
        runForEntity(plugin, entity, task, null);
    }

    public static ScheduledTask runForEntityDelayedTicks(Plugin plugin, Entity entity, Runnable task, long delayTicks) {
        if (task == null || entity == null) return null;
        if (Bukkit.getServer() == null) {
            task.run();
            return null;
        }
        if (plugin == null || !plugin.isEnabled()) {
            return null;
        }
        if (delayTicks <= 0L) {
            return runForEntity(plugin, entity, task, null);
        }
        return entity.getScheduler().runDelayed(plugin, st -> task.run(), null, delayTicks);
    }

    public static void runForSender(Plugin plugin, CommandSender sender, Runnable task) {
        if (task == null || sender == null) return;
        if (sender instanceof Entity) {
            runForEntityNowOrSchedule(plugin, (Entity) sender, task);
        } else {
            runGlobalNowOrSchedule(plugin, task);
        }
    }

    public static void cancelTask(ScheduledTask task) {
        if (task != null) {
            task.cancel();
        }
    }

    public static void cancelAll(Plugin plugin) {
        if (plugin == null || Bukkit.getServer() == null) return;
        try {
            Bukkit.getAsyncScheduler().cancelTasks(plugin);
        } catch (Throwable ignored) {
        }
        try {
            Bukkit.getGlobalRegionScheduler().cancelTasks(plugin);
        } catch (Throwable ignored) {
        }
    }
}
