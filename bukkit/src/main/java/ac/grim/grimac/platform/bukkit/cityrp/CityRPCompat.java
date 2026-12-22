package ac.grim.grimac.platform.bukkit.cityrp;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.api.AbstractCheck;
import ac.grim.grimac.api.GrimUser;
import ac.grim.grimac.api.event.ListenerPriority;
import ac.grim.grimac.api.event.events.FlagEvent;
import ac.grim.grimac.api.event.events.GrimReloadEvent;
import ac.grim.grimac.manager.init.start.StartableInitable;
import ac.grim.grimac.manager.init.stop.StoppableInitable;
import ac.grim.grimac.platform.bukkit.GrimACBukkitLoaderPlugin;
import ac.grim.grimac.player.GrimPlayer;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListenerCommon;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.entity.Pose;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerVelocityEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.scheduler.BukkitTask;
import org.jetbrains.annotations.NotNull;

import java.io.File;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.regex.Pattern;

/**
 * CityRP compatibility: suppresses Grim flags (and so their setbacks) while a player is in a state that the
 * server's own plugins drive and Grim cannot predict: XV / ModelEngine seats, Minefield Guns (right-click fire,
 * rotation-only camera kick), CursorUI (client-only game mode and hotbar sent silently), forced poses (downed,
 * prone), locked movement (cuffs) and plugin pushes (escort, dragging).
 * <p>
 * States are sampled on the main thread and stored as "active until" timestamps; the flag handler runs on the
 * player's netty thread and only reads them. Other plugins are reached by reflection, so none of them is a
 * dependency. Settings: plugins/GrimAC/cityrp.yml.
 */
public final class CityRPCompat implements StartableInitable, StoppableInitable, Listener {

    enum State { VEHICLE, GUN, CURSOR, POSE, LOCKED, PUSHED }

    private static final State[] STATES = State.values();
    private static final NamespacedKey GUN_KEY = new NamespacedKey("minefieldguns", "gun");
    /** Velocity sent within this many ticks of damage is knockback, not a plugin push. */
    private static final int DAMAGE_TICKS = 3;

    private final Map<UUID, AtomicLongArray> until = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> xvRiding = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> lastDamage = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastLog = new ConcurrentHashMap<>();
    /** Check name -> bitmask of states that exempt it (-1: never exempt). Bounded by the number of checks. */
    private final Map<String, Integer> decisions = new ConcurrentHashMap<>();

    private volatile Rules rules = Rules.DISABLED;
    /** Sampled once per tick (gun every 2): whether a player holds a gun, and rides or has a CursorUI screen. */
    private final Map<UUID, Boolean> gunHeld = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> busy = new ConcurrentHashMap<>();
    private final AimWatch aim = new AimWatch(id -> Boolean.TRUE.equals(gunHeld.get(id)) && !Boolean.TRUE.equals(busy.get(id)));
    private PacketListenerCommon aimListener;
    private BukkitTask traceTask;
    private BukkitTask task;
    private Attribute movementSpeed;
    private Method xvVehicleOfRider;
    private Object cursorApi;
    private Method cursorPointerOpen, cursorOpenScreen;
    private int tick;

    @Override
    public void start() {
        GrimACBukkitLoaderPlugin plugin = GrimACBukkitLoaderPlugin.LOADER;
        load(plugin);
        var bus = GrimAPI.INSTANCE.getEventBus();
        var grim = GrimAPI.INSTANCE.getGrimPlugin();
        bus.get(FlagEvent.class).onFlagSupplier(grim, this::onFlag, ListenerPriority.LOWEST);
        bus.get(GrimReloadEvent.class).onReload(grim, success -> load(plugin));

        if (isFolia()) {
            plugin.getLogger().warning("[CityRP] Folia: only Grim-tracked vehicles are exempt (no state sampling).");
            return;
        }
        movementSpeed = attribute("movement_speed", "generic.movement_speed");
        Bukkit.getPluginManager().registerEvents(this, plugin);
        // Hooks are looked up after every plugin has enabled.
        Bukkit.getScheduler().runTask(plugin, this::hook);
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::sample, 1L, 1L);
        aimListener = PacketEvents.getAPI().getEventManager().registerListener(aim);
        traceTask = Bukkit.getScheduler().runTaskTimerAsynchronously(plugin,
                () -> aim.flushTrace(plugin.getDataFolder().toPath()), 100L, 100L);
    }

    @Override
    public void stop() {
        if (task != null) task.cancel();
        task = null;
        if (traceTask != null) traceTask.cancel();
        traceTask = null;
        if (aimListener != null) PacketEvents.getAPI().getEventManager().unregisterListener(aimListener);
        aimListener = null;
        HandlerList.unregisterAll(this);
        until.clear();
        xvRiding.clear();
        gunHeld.clear();
        busy.clear();
        lastDamage.clear();
        lastLog.clear();
        aim.clear();
    }

    // ------------------------------------------------------------------ config

    private void load(Plugin plugin) {
        try {
            File file = new File(plugin.getDataFolder(), "cityrp.yml");
            if (!file.exists()) plugin.saveResource("cityrp.yml", false);
            YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
            rules = Rules.parse(yaml);
            aim.configure(yaml.getConfigurationSection("aim"));
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "[CityRP] cityrp.yml could not be read, compatibility is off", e);
            rules = Rules.DISABLED;
        }
        decisions.clear();
    }

    record Rules(boolean enabled, boolean debug, List<Pattern> never, long[] graceNanos, List<List<Pattern>> checks) {
        static final Rules DISABLED = new Rules(false, false, List.of(), new long[STATES.length], List.of());

        static Rules parse(YamlConfiguration c) {
            long[] grace = new long[STATES.length];
            List<List<Pattern>> checks = new ArrayList<>();
            ConfigurationSection states = c.getConfigurationSection("states");
            for (State s : STATES) {
                ConfigurationSection sec = states == null ? null : states.getConfigurationSection(s.name().toLowerCase(Locale.ROOT));
                long ms = sec == null ? 0 : Math.max(0, Math.min(60_000, sec.getLong("grace-ms", 1500)));
                grace[s.ordinal()] = ms * 1_000_000L;
                checks.add(sec == null ? List.of() : patterns(sec.getStringList("checks")));
            }
            return new Rules(c.getBoolean("enabled", true), c.getBoolean("debug", false),
                    patterns(c.getStringList("never-exempt")), grace, checks);
        }

        private static List<Pattern> patterns(List<String> globs) {
            List<Pattern> out = new ArrayList<>();
            for (String g : globs) {
                if (g == null || g.isBlank()) continue;
                StringBuilder re = new StringBuilder();
                for (String part : g.trim().split("\\*", -1)) {
                    if (!re.isEmpty()) re.append(".*");
                    re.append(Pattern.quote(part));
                }
                out.add(Pattern.compile(re.toString(), Pattern.CASE_INSENSITIVE));
            }
            return out;
        }

        static boolean any(List<Pattern> list, String name) {
            for (Pattern p : list) if (p.matcher(name).matches()) return true;
            return false;
        }

        int decide(String name) {
            if (any(never, name)) return -1;
            int mask = 0;
            for (State s : STATES) if (any(checks.get(s.ordinal()), name)) mask |= 1 << s.ordinal();
            return mask;
        }
    }

    // ------------------------------------------------------------------ flag (netty thread)

    private boolean onFlag(@NotNull GrimUser user, @NotNull AbstractCheck check, @NotNull Supplier<String> verbose,
                           boolean cancelled) {
        if (cancelled) return true;
        Rules r = rules;
        if (!r.enabled()) return false;
        String name = check.getCheckName();
        int mask = decisions.computeIfAbsent(name, r::decide);
        if (mask <= 0) return false;

        // Grim itself saw a mount packet (ModelEngine seats are packet entities): no sampling needed.
        if ((mask & bit(State.VEHICLE)) != 0 && user instanceof GrimPlayer gp && gp.inVehicle()) {
            return suppress(r, user, name, State.VEHICLE);
        }
        AtomicLongArray u = until.get(user.getUniqueId());
        if (u == null) return false;
        long now = System.nanoTime();
        for (State s : STATES) {
            if ((mask & bit(s)) != 0 && u.get(s.ordinal()) - now > 0) return suppress(r, user, name, s);
        }
        return false;
    }

    private boolean suppress(Rules r, GrimUser user, String check, State state) {
        if (r.debug()) {
            long now = System.currentTimeMillis();
            Long last = lastLog.get(user.getUniqueId());
            if (last == null || now - last >= 1000) {
                lastLog.put(user.getUniqueId(), now);
                GrimACBukkitLoaderPlugin.LOADER.getLogger().info("[CityRP] suppressed " + check + " for "
                        + user.getName() + " (" + state.name().toLowerCase(Locale.ROOT) + ")");
            }
        }
        return true;
    }

    private static int bit(State s) {
        return 1 << s.ordinal();
    }

    // ------------------------------------------------------------------ sampling (main thread)

    private void sample() {
        Rules r = rules;
        tick++;
        // XV walks every vehicle per call; the 3 s vehicle grace covers the gap between samples
        boolean xvTick = xvVehicleOfRider != null && (tick & 3) == 0;
        boolean gunTick = (tick & 1) == 0;
        long now = System.nanoTime();
        for (Player p : Bukkit.getOnlinePlayers()) {
            UUID id = p.getUniqueId();
            if (xvTick) xvRiding.put(id, xvRider(p));
            if (gunTick) gunHeld.put(id, holdsGun(p));
            boolean riding = p.isInsideVehicle() || Boolean.TRUE.equals(xvRiding.get(id));
            boolean cursor = cursorOpen(p);
            busy.put(id, riding || cursor);
            if (!r.enabled()) continue;
            if (riding) mark(r, id, State.VEHICLE, now);
            if (Boolean.TRUE.equals(gunHeld.get(id))) mark(r, id, State.GUN, now);
            if (cursor) mark(r, id, State.CURSOR, now);
            if (p.getPose() == Pose.SWIMMING && !p.isInWater()) mark(r, id, State.POSE, now);
            if (movementLocked(p)) mark(r, id, State.LOCKED, now);
        }
    }

    private void mark(Rules r, UUID id, State s, long now) {
        long grace = r.graceNanos()[s.ordinal()];
        if (grace <= 0) return;
        until.computeIfAbsent(id, k -> new AtomicLongArray(STATES.length)).set(s.ordinal(), now + grace);
    }

    private static boolean holdsGun(Player p) {
        ItemStack it = p.getInventory().getItemInMainHand();
        if (it.getType() != Material.PAPER || !it.hasItemMeta()) return false;
        ItemMeta meta = it.getItemMeta();
        return meta != null && meta.getPersistentDataContainer().has(GUN_KEY, PersistentDataType.STRING);
    }

    private boolean movementLocked(Player p) {
        if (movementSpeed == null) return false;
        AttributeInstance a = p.getAttribute(movementSpeed);
        return a != null && a.getValue() <= 1.0E-4;
    }

    // ------------------------------------------------------------------ events

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent e) {
        if (e.getEntity() instanceof Player p) lastDamage.put(p.getUniqueId(), Bukkit.getCurrentTick());
    }

    /** A velocity with no damage just before it comes from a plugin (escort, dragging), not knockback. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onVelocity(PlayerVelocityEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        Integer hit = lastDamage.get(id);
        if (hit != null && Bukkit.getCurrentTick() - hit <= DAMAGE_TICKS) return;
        mark(rules, id, State.PUSHED, System.nanoTime());
    }

    /** A shot marks the gun state at once, without waiting for the next sample. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onInteract(PlayerInteractEvent e) {
        if (e.getItem() == null || e.getItem().getType() != Material.PAPER || !holdsGun(e.getPlayer())) return;
        mark(rules, e.getPlayer().getUniqueId(), State.GUN, System.nanoTime());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        until.remove(id);
        xvRiding.remove(id);
        gunHeld.remove(id);
        busy.remove(id);
        lastDamage.remove(id);
        lastLog.remove(id);
        aim.quit(id);
    }

    // ------------------------------------------------------------------ optional plugins (reflection)

    private void hook() {
        var log = GrimACBukkitLoaderPlugin.LOADER.getLogger();
        Plugin xv = Bukkit.getPluginManager().getPlugin("xv");
        if (xv != null && xv.isEnabled()) {
            try {
                Class<?> api = Class.forName("phonon.xv.api.XVApi", true, xv.getClass().getClassLoader());
                xvVehicleOfRider = api.getMethod("vehicleOfRider", Player.class);
                log.info("[CityRP] XV hooked");
            } catch (ReflectiveOperationException | LinkageError e) {
                log.warning("[CityRP] XV found but XVApi.vehicleOfRider is missing: " + e);
            }
        }
        for (Class<?> service : Bukkit.getServicesManager().getKnownServices()) {
            if (!service.getName().equals("dev.cursorui.api.CursorUiApi")) continue;
            try {
                RegisteredServiceProvider<?> reg = Bukkit.getServicesManager().getRegistration(service);
                if (reg == null) break;
                cursorPointerOpen = service.getMethod("isPointerOpen", Player.class);
                cursorOpenScreen = service.getMethod("openScreen", Player.class);
                cursorApi = reg.getProvider();
                log.info("[CityRP] CursorUI hooked");
            } catch (ReflectiveOperationException | LinkageError e) {
                log.warning("[CityRP] CursorUI found but its API differs: " + e);
            }
            break;
        }
    }

    private boolean xvRider(Player p) {
        try {
            return xvVehicleOfRider.invoke(null, p) != null;
        } catch (ReflectiveOperationException | RuntimeException e) {
            xvVehicleOfRider = null;
            GrimACBukkitLoaderPlugin.LOADER.getLogger().warning("[CityRP] XV hook disabled: " + e);
            return false;
        }
    }

    private boolean cursorOpen(Player p) {
        if (cursorApi == null) return false;
        try {
            if (Boolean.TRUE.equals(cursorPointerOpen.invoke(cursorApi, p))) return true;
            return cursorOpenScreen.invoke(cursorApi, p) instanceof Optional<?> o && o.isPresent();
        } catch (ReflectiveOperationException | RuntimeException e) {
            cursorApi = null;
            GrimACBukkitLoaderPlugin.LOADER.getLogger().warning("[CityRP] CursorUI hook disabled: " + e);
            return false;
        }
    }

    private static Attribute attribute(String... keys) {
        for (String k : keys) {
            try {
                Attribute a = Registry.ATTRIBUTE.get(NamespacedKey.minecraft(k));
                if (a != null) return a;
            } catch (RuntimeException ignored) {
                // key format differs between versions; try the next one
            }
        }
        return null;
    }

    private static boolean isFolia() {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }
}
