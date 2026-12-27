package com.mystipixel.royalbank.hooks;

import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.logging.Level;

/** RoyalSkyblock's own bank, as far as RoyalBank needs it: a place to pay old balances into. */
public interface SkyblockBank {

    /** Whether this RoyalSkyblock can take money from another plugin. */
    boolean canTake();

    /**
     * Pays into a player's own account on a profile. One reference is credited at most once, however often this is
     * called with it.
     *
     * @return what has been credited under the reference, now or earlier; negative when that can't be said right now.
     *         Never completes exceptionally.
     */
    CompletableFuture<Double> pay(UUID player, UUID profile, double amount, String reference);

    /** The one on the server, reached by reflection: RoyalBank has no build dependency on RoyalSkyblock. */
    final class OnServer implements SkyblockBank {

        private static final String API = "com.mystipixel.royalskyblock.api.RoyalSkyblockApi";
        private static final String SOURCE = "RoyalBank";

        private final Plugin plugin;
        private final Supplier<Plugin> skyblock;

        public OnServer(Plugin plugin) {
            this.plugin = plugin;
            this.skyblock = () -> plugin.getServer().getPluginManager().getPlugin("RoyalSkyblock");
        }

        @Override
        public boolean canTake() {
            return method() != null;
        }

        private Method method() {
            Plugin other = skyblock.get();
            if (other == null || !other.isEnabled()) {
                return null;
            }
            try {
                return Class.forName(API, true, other.getClass().getClassLoader())
                        .getMethod("payIntoBank", UUID.class, UUID.class, double.class, String.class, String.class);
            } catch (ReflectiveOperationException | LinkageError older) {
                return null;
            }
        }

        @Override
        public CompletableFuture<Double> pay(UUID player, UUID profile, double amount, String reference) {
            Method method = method();
            if (method == null) {
                return CompletableFuture.completedFuture(-1.0);
            }
            try {
                CompletableFuture<?> answer = (CompletableFuture<?>) method.invoke(null, player, profile, amount, reference, SOURCE);
                return answer.handle((credited, failure) -> credited instanceof Double sum && Double.isFinite(sum) ? sum : -1.0);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                plugin.getLogger().log(Level.WARNING, "Could not ask RoyalSkyblock to take a balance", failure);
                return CompletableFuture.completedFuture(-1.0);
            }
        }
    }
}
