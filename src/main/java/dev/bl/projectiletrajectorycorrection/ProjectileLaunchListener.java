package dev.bl.projectiletrajectorycorrection;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.EnderPearl;
import org.bukkit.entity.Firework;
import org.bukkit.entity.FishHook;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.ThrownExpBottle;
import org.bukkit.entity.ThrownPotion;
import org.bukkit.entity.WindCharge;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityShootBowEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.projectiles.ProjectileSource;
import org.bukkit.util.Vector;

import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Removes the random scatter from every player shot, and does the extra pearl
 * catch handling for ender pearls and wind charges. This plugin exists for
 * pearl catches: everything else only loses its scatter and otherwise stays
 * exactly vanilla.
 *
 * Thrown items, tridents and bows go through vanilla's shootFromRotation:
 *     velocity = (normalize(aim) + randomNoise) * power
 *                + (known.x, onGround ? 0 : known.y, known.z)
 * We subtract the exact inertia (see {@link ShooterInertia}), rebuild the shot
 * along the aim without the scatter, and add vanilla's inertia back.
 *
 * Ender pearls and wind charges only: when aimed within /ptc inertia angle
 * (default 5) of straight up, the horizontal and vertical inertia are left out
 * per /ptc horizontal and /ptc vertical (default: horizontal removed, vertical
 * kept), the same rule in every state (walking, jumping, falling, gliding). A
 * wind charge is also spawned where the player was a few ticks earlier
 * (/ptc rewind) - always, or only while gliding (/ptc rewind elytraonly) - and
 * only when aimed within /ptc rewind angle (default 5) of straight up.
 *
 * Crossbows fire WITHOUT any shooter inertia, at the aim rotated about the
 * player's up axis (multishot spreads the side arrows), so a crossbow shot is
 * snapped back onto that direction. A fishing bobber is thrown by its own
 * formula (no inertia either); it is rebuilt with that formula minus the
 * scatter. Firework rockets used by hand are left untouched.
 */
public final class ProjectileLaunchListener implements Listener {

    /** Multishot's default side angle, and how close a shot must be to snap. */
    private static final double[] CROSSBOW_ANGLES = {0.0, 10.0, -10.0};
    private static final double CROSSBOW_SNAP_DEG = 3.0;

    /** Potions and experience bottles are thrown 20 degrees above the aim. */
    private static final float LOBBED_PITCH_OFFSET = -20.0f;

    private final Plugin plugin;
    private final PlayerMovementTracker tracker;
    private final Set<UUID> crossbowShots = new HashSet<>();

    public ProjectileLaunchListener(Plugin plugin, PlayerMovementTracker tracker) {
        this.plugin = plugin;
        this.tracker = tracker;
    }

    // Fired right before the projectile is spawned (and ProjectileLaunchEvent).
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onShootBow(EntityShootBowEvent event) {
        if (!(event.getEntity() instanceof Player)) return;
        ItemStack bow = event.getBow();
        if (bow == null || bow.getType() != Material.CROSSBOW) return;
        UUID id = event.getProjectile().getUniqueId();
        crossbowShots.add(id);
        Bukkit.getScheduler().runTask(plugin, () -> crossbowShots.remove(id));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onProjectileLaunch(ProjectileLaunchEvent event) {
        Projectile projectile = event.getEntity();
        ProjectileSource shooter = projectile.getShooter();
        if (!(shooter instanceof Player player)) return;

        Vector v = projectile.getVelocity();
        Location eye = player.getEyeLocation();
        Vector look = eye.getDirection();
        if (look.lengthSquared() < 1.0e-9) return;

        if (crossbowShots.remove(projectile.getUniqueId())) {
            straightenCrossbowShot(projectile, v, eye, look);
            return;
        }

        // A rocket used by hand (set off from the ground, or an elytra boost) is
        // not thrown along the aim: vanilla launches it straight up, and a rocket
        // grows any sideways speed by 15% every tick. Leave it exactly as vanilla.
        if (projectile instanceof Firework) return;

        if (projectile instanceof FishHook) {
            projectile.setVelocity(fishingHookVelocity(player.getLocation()));
            return;
        }

        // The direction vanilla actually throws in.
        Vector aim = look;
        if (projectile instanceof ThrownPotion || projectile instanceof ThrownExpBottle) {
            // Vanilla (shootFromRotation with zRot -20) only lifts the vertical
            // part: horizontal stays cos(pitch), so looking straight up or down
            // still throws straight up or down.
            double yaw = Math.toRadians(eye.getYaw());
            double pitch = Math.toRadians(eye.getPitch());
            double lifted = Math.toRadians(eye.getPitch() + LOBBED_PITCH_OFFSET);
            aim = new Vector(-Math.sin(yaw) * Math.cos(pitch), -Math.sin(lifted),
                Math.cos(yaw) * Math.cos(pitch)).normalize();
        }

        // Exactly what vanilla added; estimate only if the server can't tell us.
        Vector applied = ShooterInertia.of(player);
        boolean exact = applied != null;
        if (applied == null) {
            Vector est = tracker.getVelocity(player.getUniqueId());
            applied = new Vector(est.getX(), player.isOnGround() ? 0.0 : est.getY(), est.getZ());
        }

        // Raw shot = (aim + noise) * power. Power = the part along the aim.
        Vector shot = v.clone().subtract(applied);
        double power = shot.dot(aim);
        if (power <= 0.0) power = shot.length();

        // Scatter is always gone and vanilla's inertia goes back in - except for
        // a pearl or wind charge aimed within /ptc inertia angle of straight up,
        // where each axis is left out if enabled (/ptc horizontal, /ptc vertical).
        boolean pearlCatch = projectile instanceof EnderPearl || projectile instanceof WindCharge;
        boolean nearUp = pearlCatch && 90.0 + eye.getPitch() <= Settings.inertiaAngle();
        Vector newVel = aim.clone().multiply(power);
        if (!nearUp || !Settings.removeHorizontal()) {
            newVel.setX(newVel.getX() + applied.getX());
            newVel.setZ(newVel.getZ() + applied.getZ());
        }
        if (!nearUp || !Settings.removeVertical()) {
            newVel.setY(newVel.getY() + applied.getY());
        }
        projectile.setVelocity(newVel);

        int rewound = 0;
        if (projectile instanceof WindCharge
                && (!Settings.rewindElytraOnly() || player.isGliding())
                && 90.0 + eye.getPitch() <= Settings.rewindAngle()) {
            rewound = rewindSpawn(player, projectile);
        }

        if (PtcDebug.on(player)) {
            debugThrow(player, projectile, eye, v, applied, exact, newVel);
            if (rewound > 0) {
                PtcDebug.send(player, " spawn rewound " + rewound + " ticks");
            }
        }
    }

    /**
     * Wind charge: move the spawn point to where the player was a few
     * ticks ago (/ptc rewind), keeping the current aim. The charge keeps the
     * same offset from the player that vanilla gave it.
     *
     * @return ticks rewound, or 0 if nothing was changed
     */
    private int rewindSpawn(Player player, Projectile projectile) {
        int ticks = Settings.rewindTicks();
        if (ticks <= 0) return 0;
        Location past = tracker.getLocationTicksAgo(player.getUniqueId(), ticks);
        if (past == null || past.getWorld() != player.getWorld()) return 0;

        Location now = player.getLocation();
        Location spawn = projectile.getLocation();
        Location target = spawn.clone().add(
            past.getX() - now.getX(), past.getY() - now.getY(), past.getZ() - now.getZ());
        return moveUnspawned(projectile, target) ? ticks : 0;
    }

    /** Moves a projectile that is still being launched (not yet in the world). */
    private static boolean moveUnspawned(Projectile projectile, Location target) {
        try {
            Object handle = projectile.getClass().getMethod("getHandle").invoke(projectile);
            handle.getClass().getMethod("setPos", double.class, double.class, double.class)
                .invoke(handle, target.getX(), target.getY(), target.getZ());
            return true;
        } catch (Throwable ignored) {
            return projectile.teleport(target);
        }
    }

    private static void debugThrow(Player player, Projectile projectile, Location eye,
                                   Vector vanilla, Vector applied, boolean exact, Vector newVel) {
        PtcDebug.send(player, projectile.getType().name()
            + " pitch=" + PtcDebug.f(eye.getPitch()) + " yaw=" + PtcDebug.f(eye.getYaw())
            + " gliding=" + player.isGliding() + " onGround=" + player.isOnGround());
        PtcDebug.send(player, " vanilla=" + PtcDebug.v(vanilla)
            + " inertia=" + PtcDebug.v(applied) + (exact ? " [exact]" : " [ESTIMATE]"));
        PtcDebug.send(player, " result=" + PtcDebug.v(newVel)
            + " horizSpeed=" + PtcDebug.f(Math.hypot(newVel.getX(), newVel.getZ())));

        if (projectile instanceof org.bukkit.entity.WindCharge) {
            Location spawn = projectile.getLocation();
            org.bukkit.entity.EnderPearl nearest = null;
            double nd = Double.MAX_VALUE;
            for (org.bukkit.entity.EnderPearl ep
                    : spawn.getWorld().getEntitiesByClass(org.bukkit.entity.EnderPearl.class)) {
                if (!ep.isValid() || ep.getShooter() != player) continue;
                Location l = ep.getLocation();
                double d = Math.hypot(l.getX() - spawn.getX(), l.getZ() - spawn.getZ());
                if (d < nd) {
                    nd = d;
                    nearest = ep;
                }
            }
            if (nearest != null) {
                PtcDebug.send(player, " charge spawned horiz " + PtcDebug.f(nd)
                    + " from pearl (hit reach " + PtcDebug.f(Settings.reach()) + "), pearl vel=" + PtcDebug.v(nearest.getVelocity())
                    + " pearl age=" + nearest.getTicksLived() + "t");
            }
        }
    }

    private static volatile Method mthSin, mthCos;
    private static volatile boolean mthBroken;

    /**
     * Vanilla's FishingHook(Player, ...) velocity without its scatter:
     *     dir = (-sin(-yRot - 180), clamp(-sin(-xRot) / -cos(-xRot), -5, 5), -cos(-yRot - 180))
     *     velocity = dir * (0.6 / |dir| + triangle(0.5, 0.0103365))   per axis
     * The triangle noise is replaced by its centre, 0.5. Same float math and the
     * same sine table (Mth) as vanilla, so only the scatter differs. No inertia.
     */
    private static Vector fishingHookVelocity(Location rot) {
        float xRot = rot.getPitch();
        float yRot = rot.getYaw();
        float f2 = mcCos(-yRot * 0.017453292f - 3.1415927f);
        float f3 = mcSin(-yRot * 0.017453292f - 3.1415927f);
        float f4 = -mcCos(-xRot * 0.017453292f);
        float f5 = mcSin(-xRot * 0.017453292f);
        float y = Math.max(-5.0f, Math.min(5.0f, -(f5 / f4)));
        double dx = -f3, dy = y, dz = -f2;
        double k = 0.6 / Math.sqrt(dx * dx + dy * dy + dz * dz) + 0.5;
        return new Vector(dx * k, dy * k, dz * k);
    }

    private static float mcSin(float a) { return mth(true, a); }
    private static float mcCos(float a) { return mth(false, a); }

    /** net.minecraft.util.Mth.sin/cos (a lookup table), or Math if unavailable. */
    private static float mth(boolean sin, float a) {
        if (!mthBroken) {
            try {
                if (mthSin == null) {
                    Class<?> mth = Class.forName("net.minecraft.util.Mth", true,
                        Bukkit.getServer().getClass().getClassLoader());
                    mthCos = find(mth, "cos");
                    mthSin = find(mth, "sin");
                }
                Method m = sin ? mthSin : mthCos;
                Object r = m.getParameterTypes()[0] == double.class
                    ? m.invoke(null, (double) a) : m.invoke(null, a);
                return ((Number) r).floatValue();
            } catch (Throwable t) {
                mthBroken = true;
            }
        }
        return (float) (sin ? Math.sin(a) : Math.cos(a));
    }

    private static Method find(Class<?> c, String name) throws NoSuchMethodException {
        try {
            return c.getMethod(name, double.class);
        } catch (NoSuchMethodException e) {
            return c.getMethod(name, float.class);
        }
    }

    private void straightenCrossbowShot(Projectile projectile, Vector v, Location eye, Vector look) {
        // Vanilla: getUpVector = view vector at (xRot - 90, yRot).
        Vector up = new Location(null, 0, 0, 0, eye.getYaw(), eye.getPitch() - 90.0f).getDirection();
        Vector side = up.getCrossProduct(look);

        // The intended direction is the aim rotated about `up`, so it has no
        // component along `up`: whatever is there is pure scatter.
        double a = Math.atan2(v.dot(side), v.dot(look));
        double deg = Math.toDegrees(a);
        for (double target : CROSSBOW_ANGLES) {
            if (Math.abs(deg - target) <= CROSSBOW_SNAP_DEG) {
                a = Math.toRadians(target);
                break;
            }
        }
        Vector dir = look.clone().multiply(Math.cos(a)).add(side.clone().multiply(Math.sin(a)));
        double power = v.dot(dir);
        if (power <= 0.0) return;
        projectile.setVelocity(dir.multiply(power));
    }
}
