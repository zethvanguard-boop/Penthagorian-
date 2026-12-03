package com.penthagorian;

import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.block.AbstractFireBlock;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.entity.projectile.FireballEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.particle.ParticleEffect;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.registry.tag.DamageTypeTags;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvent;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.TypedActionResult;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.GameRules;
import net.minecraft.world.RaycastContext;

import java.util.*;

/**
 * Penthagorian: Fire Hero (Nexus Comics/Studios)
 * /firehero toggles the powers (and makes you immune to fire + explosions).
 * Keys: F flight, X blast, C beam, R meteor, V transformation.
 * Commands: /fire flight|blast|beam|meteor|transform
 * Or hold a FIRE CHARGE: click = ability, sneak+click = switch.
 */
public class PenthagorianFire implements ModInitializer {

    public static final Identifier ABILITY_PACKET = new Identifier("penthagorianfire", "ability");

    static final String[] NAMES = {
            "Fire Flight", "Fire Blast", "Fire Beam", "Meteor Strike", "Fire Transformation"
    };

    static final class State {
        boolean hero;
        int selected;
        boolean flying;
        int beamTicks;
        int introTicks;
        int transformTicks;
        int blastCharge;
        int igniteTicks;
        int takeoffTicks;
        final long[] ready = new long[5];
    }

    static final class Meteor {
        ServerWorld world;
        UUID owner;
        double x, z, groundY;
        int delay;
    }

    static final class Trail {
        FireballEntity e;
        Vec3d last;
        boolean meteor;
    }

    static final Map<UUID, State> STATES = new HashMap<>();
    static final List<Meteor> METEORS = new ArrayList<>();
    static final List<Trail> TRAILS = new ArrayList<>();
    static final Random RNG = new Random();

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                dispatcher.register(CommandManager.literal("firehero").executes(ctx -> {
                    ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
                    State st = state(p);
                    st.hero = !st.hero;
                    if (st.hero) {
                        st.igniteTicks = 16;
                        ServerWorld w = p.getServerWorld();
                        snd(w, p.getX(), p.getY(), p.getZ(), SoundEvents.ITEM_FIRECHARGE_USE, 1.5f, 0.6f);
                        snd(w, p.getX(), p.getY(), p.getZ(), SoundEvents.ENTITY_BLAZE_SHOOT, 1.2f, 0.5f);
                        say(p, "FIRE HERO ACTIVATED!");
                    } else {
                        endAll(p, st);
                        say(p, "Fire Hero OFF");
                    }
                    return 1;
                })));

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                dispatcher.register(CommandManager.literal("fire")
                        .then(CommandManager.literal("flight").executes(ctx -> runAbility(ctx, 0)))
                        .then(CommandManager.literal("blast").executes(ctx -> runAbility(ctx, 1)))
                        .then(CommandManager.literal("beam").executes(ctx -> runAbility(ctx, 2)))
                        .then(CommandManager.literal("meteor").executes(ctx -> runAbility(ctx, 3)))
                        .then(CommandManager.literal("transform").executes(ctx -> runAbility(ctx, 4)))));

        // Keybinds (X/C/F/V/R) send the ability number from the client
        ServerPlayNetworking.registerGlobalReceiver(ABILITY_PACKET, (server, player, handler, buf, responseSender) -> {
            int id = buf.readInt();
            server.execute(() -> keyAbility(player, id));
        });

        UseItemCallback.EVENT.register((player, world, hand) -> {
            ItemStack stack = player.getStackInHand(hand);
            if (hand != Hand.MAIN_HAND || !stack.isOf(Items.FIRE_CHARGE)) {
                return TypedActionResult.pass(stack);
            }
            State st = STATES.get(player.getUuid());
            if (st == null || !st.hero) return TypedActionResult.pass(stack);
            if (!world.isClient() && player instanceof ServerPlayerEntity sp) trigger(sp, st);
            return TypedActionResult.success(stack);
        });

        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            ItemStack stack = player.getStackInHand(hand);
            if (hand != Hand.MAIN_HAND || !stack.isOf(Items.FIRE_CHARGE)) return ActionResult.PASS;
            State st = STATES.get(player.getUuid());
            if (st == null || !st.hero) return ActionResult.PASS;
            if (!world.isClient() && player instanceof ServerPlayerEntity sp) trigger(sp, st);
            return ActionResult.SUCCESS;
        });

        // Your hits set enemies ablaze (longer when transformed)
        AttackEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
            if (!world.isClient()) {
                State st = STATES.get(player.getUuid());
                if (st != null && st.hero) entity.setOnFireFor(st.transformTicks > 0 ? 10 : 5);
            }
            return ActionResult.PASS;
        });

        // The hero cannot be hurt by fire or explosions (including their own)
        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) -> {
            if (entity instanceof ServerPlayerEntity sp) {
                State st = STATES.get(sp.getUuid());
                if (st != null && st.hero
                        && (source.isIn(DamageTypeTags.IS_FIRE) || source.isIn(DamageTypeTags.IS_EXPLOSION))) {
                    return false;
                }
            }
            return true;
        });

        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (entity instanceof ServerPlayerEntity sp) {
                State st = STATES.get(sp.getUuid());
                if (st != null) endAll(sp, st);
            }
        });

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            ServerPlayerEntity sp = handler.getPlayer();
            State st = STATES.remove(sp.getUuid());
            if (st != null) endAll(sp, st);
        });

        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            for (ServerPlayerEntity sp : server.getPlayerManager().getPlayerList()) {
                State st = STATES.get(sp.getUuid());
                if (st != null) endAll(sp, st);
            }
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
                State st = STATES.get(p.getUuid());
                if (st == null || !st.hero) continue;
                ServerWorld w = p.getServerWorld();
                long t = w.getTime();

                p.extinguish();
                if (t % 6 == 0 && st.transformTicks == 0) {
                    w.spawnParticles(ParticleTypes.FLAME, p.getX(), p.getY() + 1.0, p.getZ(), 2, 0.3, 0.6, 0.3, 0.01);
                }
                if (st.igniteTicks > 0) {
                    igniteTick(p, w, st);
                    st.igniteTicks--;
                }
                if (st.flying) flightTick(p, w);
                if (st.takeoffTicks > 0) {
                    takeoffTick(p, w, st);
                    st.takeoffTicks--;
                }
                if (st.blastCharge > 0) {
                    chargeTick(p, w, st);
                    st.blastCharge--;
                    if (st.blastCharge == 0) launchBlast(p, w, st);
                }
                if (st.beamTicks > 0) {
                    beamTick(p, w, st);
                    st.beamTicks--;
                }
                if (st.introTicks > 0) {
                    introTick(p, w, st);
                    st.introTicks--;
                }
                if (st.transformTicks > 0) {
                    auraTick(p, w);
                    st.transformTicks--;
                    if (st.transformTicks == 0) {
                        endTransformEffects(p);
                        ring(w, ParticleTypes.FLAME, p.getX(), p.getY() + 0.5, p.getZ(), 2.5, 40, 0.1);
                        say(p, "Fire form fades...");
                    }
                }
            }
            trailTick();
            meteorTick();
        });
    }

    // ---------- helpers ----------

    static State state(ServerPlayerEntity p) {
        return STATES.computeIfAbsent(p.getUuid(), k -> new State());
    }

    static void say(ServerPlayerEntity p, String text) {
        p.sendMessage(Text.literal(text).formatted(Formatting.GOLD, Formatting.BOLD), true);
    }

    static void snd(ServerWorld w, double x, double y, double z, SoundEvent s, float vol, float pitch) {
        w.playSound(null, x, y, z, s, SoundCategory.PLAYERS, vol, pitch);
    }

    static void ring(ServerWorld w, ParticleEffect type, double x, double y, double z,
                     double r, int n, double speed) {
        for (int i = 0; i < n; i++) {
            double a = i * Math.PI * 2 / n;
            w.spawnParticles(type, x + Math.cos(a) * r, y, z + Math.sin(a) * r, 1, 0, 0, 0, speed);
        }
    }

    static int runAbility(CommandContext<ServerCommandSource> ctx, int id) throws CommandSyntaxException {
        keyAbility(ctx.getSource().getPlayerOrThrow(), id);
        return 1;
    }

    static void trigger(ServerPlayerEntity p, State st) {
        if (p.isSneaking()) {
            st.selected = (st.selected + 1) % NAMES.length;
            say(p, "[Fire] " + NAMES[st.selected] + " (" + (st.selected + 1) + "/" + NAMES.length + ")");
        } else {
            activate(p, st, st.selected);
        }
    }

    static void keyAbility(ServerPlayerEntity p, int id) {
        State st = STATES.get(p.getUuid());
        if (st == null || !st.hero) {
            say(p, "Type /firehero first!");
            return;
        }
        if (id < 0 || id >= NAMES.length) return;
        st.selected = id;
        activate(p, st, id);
    }

    static void activate(ServerPlayerEntity p, State st, int s) {
        ServerWorld w = p.getServerWorld();
        long now = w.getTime();
        if (now < st.ready[s]) {
            say(p, NAMES[s] + " is recharging...");
            return;
        }
        boolean strong = st.transformTicks > 0;

        switch (s) {
            case 0 -> {
                if (st.flying) {
                    stopFlight(p, st);
                    say(p, "Fire Flight off");
                } else {
                    startFlight(p, st);
                }
                st.ready[0] = now + 10;
            }
            case 1 -> {
                if (st.blastCharge > 0) return;
                st.blastCharge = 8;
                snd(w, p.getX(), p.getY(), p.getZ(), SoundEvents.ITEM_FIRECHARGE_USE, 1.5f, 0.5f);
                st.ready[1] = now + 30;
            }
            case 2 -> {
                if (st.beamTicks > 0) return;
                st.beamTicks = 40;
                snd(w, p.getX(), p.getY(), p.getZ(), SoundEvents.ENTITY_BLAZE_SHOOT, 1.5f, 0.5f);
                st.ready[2] = now + 100;
            }
            case 3 -> {
                HitResult hit = p.raycast(60, 1.0f, false);
                Vec3d target = hit.getPos();
                double skyY = Math.min(target.y + 26, w.getTopY() - 2);
                w.spawnParticles(ParticleTypes.LARGE_SMOKE, target.x, skyY, target.z, 80, 5, 1.5, 5, 0.02);
                w.spawnParticles(ParticleTypes.FLAME, target.x, skyY, target.z, 60, 5, 1.5, 5, 0.05);
                snd(w, target.x, target.y, target.z, SoundEvents.ENTITY_LIGHTNING_BOLT_THUNDER, 4.0f, 0.6f);
                for (int i = 0; i < 8; i++) {
                    Meteor m = new Meteor();
                    m.world = w;
                    m.owner = p.getUuid();
                    m.x = target.x + (RNG.nextDouble() * 10 - 5);
                    m.z = target.z + (RNG.nextDouble() * 10 - 5);
                    m.groundY = target.y;
                    m.delay = 14 + i * 5 + RNG.nextInt(4);
                    METEORS.add(m);
                }
                st.ready[3] = now + 240;
            }
            case 4 -> {
                if (strong || st.introTicks > 0) {
                    say(p, "Already transformed!");
                    return;
                }
                st.introTicks = 40;
                st.transformTicks = 840;
                int dur = 880;
                p.addStatusEffect(new StatusEffectInstance(StatusEffects.FIRE_RESISTANCE, dur, 0, false, false));
                p.addStatusEffect(new StatusEffectInstance(StatusEffects.STRENGTH, dur, 2, false, false));
                p.addStatusEffect(new StatusEffectInstance(StatusEffects.SPEED, dur, 2, false, false));
                p.addStatusEffect(new StatusEffectInstance(StatusEffects.RESISTANCE, dur, 1, false, false));
                p.addStatusEffect(new StatusEffectInstance(StatusEffects.JUMP_BOOST, dur, 1, false, false));
                p.addStatusEffect(new StatusEffectInstance(StatusEffects.REGENERATION, dur, 1, false, false));
                p.addStatusEffect(new StatusEffectInstance(StatusEffects.GLOWING, dur, 0, false, false));
                snd(w, p.getX(), p.getY(), p.getZ(), SoundEvents.ENTITY_BLAZE_SHOOT, 2.0f, 0.4f);
                snd(w, p.getX(), p.getY(), p.getZ(), SoundEvents.ITEM_FIRECHARGE_USE, 2.0f, 0.4f);
                say(p, "FIRE FORM!");
                st.ready[4] = now + 1200;
            }
            default -> { }
        }
    }

    // ---------- ignition animation ----------

    static void igniteTick(ServerPlayerEntity p, ServerWorld w, State st) {
        int k = 16 - st.igniteTicks;
        ring(w, ParticleTypes.FLAME, p.getX(), p.getY() + 0.2 + k * 0.1, p.getZ(), 0.4 + k * 0.4, 28, 0.04);
        w.spawnParticles(ParticleTypes.FLAME, p.getX(), p.getY() + k * 0.15, p.getZ(), 6, 0.3, 0.2, 0.3, 0.05);
    }

    // ---------- flight ----------

    static void startFlight(ServerPlayerEntity p, State st) {
        if (p.isCreative() || p.isSpectator()) {
            say(p, "You can already fly in this mode");
            return;
        }
        st.flying = true;
        st.takeoffTicks = 15;
        p.getAbilities().allowFlying = true;
        p.getAbilities().flying = true;
        p.getAbilities().setFlySpeed(0.15f);
        p.sendAbilitiesUpdate();
        ServerWorld w = p.getServerWorld();
        snd(w, p.getX(), p.getY(), p.getZ(), SoundEvents.ENTITY_FIREWORK_ROCKET_LAUNCH, 2.0f, 0.7f);
        snd(w, p.getX(), p.getY(), p.getZ(), SoundEvents.ENTITY_GENERIC_EXPLODE, 1.0f, 1.4f);
        w.spawnParticles(ParticleTypes.EXPLOSION_EMITTER, p.getX(), p.getY() + 0.3, p.getZ(), 1, 0, 0, 0, 0);
        say(p, "FIRE FLIGHT - click again to land");
    }

    static void stopFlight(ServerPlayerEntity p, State st) {
        if (!st.flying) return;
        st.flying = false;
        p.getAbilities().allowFlying = false;
        p.getAbilities().flying = false;
        p.getAbilities().setFlySpeed(0.05f);
        p.sendAbilitiesUpdate();
        p.addStatusEffect(new StatusEffectInstance(StatusEffects.SLOW_FALLING, 100, 0, false, false));
    }

    static void takeoffTick(ServerPlayerEntity p, ServerWorld w, State st) {
        int k = 15 - st.takeoffTicks;
        ring(w, ParticleTypes.FLAME, p.getX(), p.getY() + 0.2, p.getZ(), 0.5 + k * 0.5, 28, 0.05);
        w.spawnParticles(ParticleTypes.FLAME, p.getX(), p.getY() + k * 0.3, p.getZ(), 8, 0.2, 0.2, 0.2, 0.06);
    }

    static void flightTick(ServerPlayerEntity p, ServerWorld w) {
        p.fallDistance = 0;
        long t = w.getTime();
        double x = p.getX(), y = p.getY(), z = p.getZ();
        w.spawnParticles(ParticleTypes.FLAME, x, y + 0.3, z, 8, 0.3, 0.2, 0.3, 0.03);
        w.spawnParticles(ParticleTypes.SOUL_FIRE_FLAME, x, y + 0.5, z, 2, 0.15, 0.2, 0.15, 0.01);
        w.spawnParticles(ParticleTypes.SMOKE, x, y + 0.4, z, 3, 0.25, 0.15, 0.25, 0.01);
        if (t % 3 == 0) w.spawnParticles(ParticleTypes.LAVA, x, y + 0.5, z, 1, 0.3, 0.2, 0.3, 0);
        double a = t * 0.7;
        for (int i = 0; i < 2; i++) {
            double ang = a + i * Math.PI;
            w.spawnParticles(ParticleTypes.FLAME, x + Math.cos(ang) * 0.9, y + 0.9, z + Math.sin(ang) * 0.9, 1, 0, 0, 0, 0);
        }
        if (t % 2 == 0) wings(p, w, t);
    }

    // ---------- phoenix wings of fire ----------

    static void wings(ServerPlayerEntity p, ServerWorld w, long t) {
        double yaw = Math.toRadians(p.getBodyYaw());
        double fx = -Math.sin(yaw), fz = Math.cos(yaw);
        double rx = -fz, rz = fx;
        double flap = Math.sin(t * 0.25) * 0.25;
        double bx = p.getX() - fx * 0.3, by = p.getY() + 1.3, bz = p.getZ() - fz * 0.3;
        for (int side = -1; side <= 1; side += 2) {
            for (int i = 0; i < 7; i++) {
                double th = -0.35 + i * 0.22 + flap;
                double len = 2.4 - Math.abs(i - 3) * 0.25;
                double dx = rx * side * Math.cos(th) - fx * 0.35;
                double dy = Math.sin(th);
                double dz = rz * side * Math.cos(th) - fz * 0.35;
                double n = Math.sqrt(dx * dx + dy * dy + dz * dz);
                dx /= n;
                dy /= n;
                dz /= n;
                for (double s = 0.6; s <= len; s += 0.6) {
                    w.spawnParticles(ParticleTypes.FLAME, bx + dx * s, by + dy * s, bz + dz * s, 1, 0.03, 0.03, 0.03, 0.0);
                }
            }
        }
    }

    // ---------- fire blast ----------

    static void chargeTick(ServerPlayerEntity p, ServerWorld w, State st) {
        Vec3d dir = p.getRotationVec(1.0f);
        Vec3d h = p.getEyePos().add(dir.multiply(1.2)).add(0, -0.3, 0);
        Vec3d up = Math.abs(dir.y) > 0.95 ? new Vec3d(1, 0, 0) : new Vec3d(0, 1, 0);
        Vec3d u = dir.crossProduct(up).normalize();
        Vec3d v = dir.crossProduct(u).normalize();
        double r = 1.8 * (st.blastCharge / 8.0);
        for (int i = 0; i < 12; i++) {
            double a = i * Math.PI * 2 / 12 + st.blastCharge * 0.5;
            Vec3d o = u.multiply(Math.cos(a) * r).add(v.multiply(Math.sin(a) * r));
            w.spawnParticles(ParticleTypes.FLAME, h.x + o.x, h.y + o.y, h.z + o.z, 1, 0, 0, 0, 0);
        }
        w.spawnParticles(ParticleTypes.SOUL_FIRE_FLAME, h.x, h.y, h.z, 2, 0.1, 0.1, 0.1, 0.01);
    }

    static void launchBlast(ServerPlayerEntity p, ServerWorld w, State st) {
        boolean strong = st.transformTicks > 0;
        Vec3d dir = p.getRotationVec(1.0f);
        Vec3d h = p.getEyePos().add(dir.multiply(1.2)).add(0, -0.3, 0);
        double[] angs = strong ? new double[]{-0.22, 0.0, 0.22} : new double[]{0.0};
        for (double a : angs) {
            double dx = dir.x * Math.cos(a) - dir.z * Math.sin(a);
            double dz = dir.x * Math.sin(a) + dir.z * Math.cos(a);
            FireballEntity fb = new FireballEntity(w, p, dx, dir.y, dz, strong ? 4 : 3);
            fb.setPosition(h.x, h.y, h.z);
            w.spawnEntity(fb);
            Trail tr = new Trail();
            tr.e = fb;
            tr.last = h;
            tr.meteor = false;
            TRAILS.add(tr);
        }
        w.spawnParticles(ParticleTypes.FLASH, h.x, h.y, h.z, 1, 0, 0, 0, 0);
        w.spawnParticles(ParticleTypes.EXPLOSION, h.x, h.y, h.z, 1, 0, 0, 0, 0);
        w.spawnParticles(ParticleTypes.FLAME, h.x, h.y, h.z, 60, 0.5, 0.5, 0.5, 0.2);
        snd(w, h.x, h.y, h.z, SoundEvents.ENTITY_GHAST_SHOOT, 2.0f, 0.8f);
        snd(w, h.x, h.y, h.z, SoundEvents.ENTITY_BLAZE_SHOOT, 1.5f, 0.6f);
        snd(w, h.x, h.y, h.z, SoundEvents.ENTITY_GENERIC_EXPLODE, 0.6f, 1.8f);
    }

    static void trailTick() {
        Iterator<Trail> it = TRAILS.iterator();
        while (it.hasNext()) {
            Trail tr = it.next();
            if (!(tr.e.getWorld() instanceof ServerWorld w)) {
                it.remove();
                continue;
            }
            if (tr.e.isRemoved()) {
                impact(w, tr.last, tr.meteor);
                it.remove();
                continue;
            }
            Vec3d pos = tr.e.getPos();
            tr.last = pos;
            double s = tr.meteor ? 0.5 : 0.25;
            w.spawnParticles(ParticleTypes.FLAME, pos.x, pos.y, pos.z, tr.meteor ? 12 : 6, s, s, s, 0.03);
            w.spawnParticles(ParticleTypes.SOUL_FIRE_FLAME, pos.x, pos.y, pos.z, 2, 0.1, 0.1, 0.1, 0.01);
            w.spawnParticles(ParticleTypes.SMOKE, pos.x, pos.y, pos.z, 3, s, s, s, 0.02);
            w.spawnParticles(ParticleTypes.LAVA, pos.x, pos.y, pos.z, 1, s, s, s, 0);
        }
    }

    static void impact(ServerWorld w, Vec3d pos, boolean meteor) {
        double big = meteor ? 1.6 : 1.0;
        w.spawnParticles(ParticleTypes.EXPLOSION_EMITTER, pos.x, pos.y + 0.5, pos.z, 1, 0, 0, 0, 0);
        w.spawnParticles(ParticleTypes.FLAME, pos.x, pos.y + 0.5, pos.z, (int) (80 * big), 1.5 * big, 1.0, 1.5 * big, 0.15);
        w.spawnParticles(ParticleTypes.LAVA, pos.x, pos.y + 0.5, pos.z, 25, 1.0, 0.5, 1.0, 0);
        w.spawnParticles(ParticleTypes.LARGE_SMOKE, pos.x, pos.y + 0.8, pos.z, 15, 1.0, 0.8, 1.0, 0.03);
        ring(w, ParticleTypes.FLAME, pos.x, pos.y + 0.3, pos.z, 2.0 * big, 36, 0.1);
        ring(w, ParticleTypes.FLAME, pos.x, pos.y + 0.3, pos.z, 3.5 * big, 48, 0.1);
        snd(w, pos.x, pos.y, pos.z, SoundEvents.ENTITY_GENERIC_EXPLODE, 1.5f, 0.7f);
    }

    // ---------- fire beam ----------

    static void beamTick(ServerPlayerEntity p, ServerWorld w, State st) {
        boolean strong = st.transformTicks > 0;
        long t = w.getTime();
        Vec3d dir = p.getRotationVec(1.0f);
        Vec3d start = p.getEyePos().add(dir.multiply(0.9)).add(0, -0.3, 0);
        double max = strong ? 45 : 30;
        Vec3d end = start.add(dir.multiply(max));

        BlockHitResult bh = w.raycast(new RaycastContext(start, end,
                RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, p));
        boolean hitBlock = bh.getType() == HitResult.Type.BLOCK;
        if (hitBlock) end = bh.getPos();
        double len = start.distanceTo(end);

        if (st.beamTicks == 40) {
            w.spawnParticles(ParticleTypes.FLASH, start.x, start.y, start.z, 1, 0, 0, 0, 0);
            w.spawnParticles(ParticleTypes.EXPLOSION, start.x, start.y, start.z, 1, 0, 0, 0, 0);
        }

        Vec3d up = Math.abs(dir.y) > 0.95 ? new Vec3d(1, 0, 0) : new Vec3d(0, 1, 0);
        Vec3d u = dir.crossProduct(up).normalize();
        Vec3d v = dir.crossProduct(u).normalize();
        double r = strong ? 0.7 : 0.5;

        for (double d = 0; d < len; d += 0.7) {
            Vec3d c = start.add(dir.multiply(d));
            w.spawnParticles(ParticleTypes.FLAME, c.x, c.y, c.z, 3, 0.12, 0.12, 0.12, 0.0);
            w.spawnParticles(ParticleTypes.SOUL_FIRE_FLAME, c.x, c.y, c.z, 1, 0.05, 0.05, 0.05, 0.0);
            double ph = d * 1.3 - t * 0.8;
            for (int k = 0; k < 2; k++) {
                double a = ph + k * Math.PI;
                Vec3d o = u.multiply(Math.cos(a) * r).add(v.multiply(Math.sin(a) * r));
                w.spawnParticles(ParticleTypes.FLAME, c.x + o.x, c.y + o.y, c.z + o.z, 1, 0.02, 0.02, 0.02, 0.0);
            }
        }

        if (hitBlock) {
            w.spawnParticles(ParticleTypes.FLAME, end.x, end.y, end.z, 15, 0.5, 0.5, 0.5, 0.08);
            w.spawnParticles(ParticleTypes.LAVA, end.x, end.y, end.z, 2, 0.4, 0.4, 0.4, 0.0);
            if (st.beamTicks % 5 == 0) {
                w.spawnParticles(ParticleTypes.EXPLOSION, end.x, end.y, end.z, 1, 0.3, 0.3, 0.3, 0);
                ring(w, ParticleTypes.FLAME, end.x, end.y + 0.2, end.z, 1.6, 20, 0.05);
            }
        }

        if (st.beamTicks % 5 == 0) {
            Box box = new Box(start, end).expand(1.2);
            List<Entity> found = w.getOtherEntities(p, box, ent -> ent instanceof LivingEntity && ent.isAlive());
            for (Entity ent : found) {
                if (ent.getBoundingBox().expand(0.4).raycast(start, end).isPresent()) {
                    ent.damage(w.getDamageSources().playerAttack(p), strong ? 9.0f : 6.0f);
                    ent.setOnFireFor(8);
                }
            }
        }

        if (hitBlock && st.beamTicks % 10 == 0) {
            BlockPos fp = bh.getBlockPos().offset(bh.getSide());
            if (w.getBlockState(fp).isAir() && w.getGameRules().getBoolean(GameRules.DO_FIRE_TICK)) {
                w.setBlockState(fp, AbstractFireBlock.getState(w, fp));
            }
        }

        if (st.beamTicks % 6 == 0) {
            snd(w, p.getX(), p.getY(), p.getZ(), SoundEvents.ENTITY_BLAZE_BURN, 1.2f, 0.8f);
        }
    }

    // ---------- meteors ----------

    static void meteorTick() {
        Iterator<Meteor> it = METEORS.iterator();
        while (it.hasNext()) {
            Meteor m = it.next();
            if (m.delay > 0) {
                m.delay--;
                ring(m.world, ParticleTypes.FLAME, m.x, m.groundY + 0.2, m.z, 2.0, 12, 0.0);
                m.world.spawnParticles(ParticleTypes.FLAME, m.x, m.groundY + 0.5, m.z, 3, 0.3, 0.6, 0.3, 0.01);
                continue;
            }
            ServerPlayerEntity owner = m.world.getServer().getPlayerManager().getPlayer(m.owner);
            if (owner != null) {
                double y = Math.min(m.groundY + 28, m.world.getTopY() - 2);
                FireballEntity fb = new FireballEntity(m.world, owner, 0, -1, 0, 3);
                fb.setPosition(m.x, y, m.z);
                fb.setVelocity(0, -1.2, 0);
                m.world.spawnEntity(fb);
                m.world.spawnParticles(ParticleTypes.FLAME, m.x, y, m.z, 30, 1, 1, 1, 0.1);
                snd(m.world, m.x, y, m.z, SoundEvents.ENTITY_GHAST_SHOOT, 2.0f, 0.5f);
                Trail tr = new Trail();
                tr.e = fb;
                tr.last = new Vec3d(m.x, y, m.z);
                tr.meteor = true;
                TRAILS.add(tr);
            }
            it.remove();
        }
    }

    // ---------- transformation ----------

    static void introTick(ServerPlayerEntity p, ServerWorld w, State st) {
        int k = 40 - st.introTicks;
        double prog = st.introTicks / 40.0;
        double x = p.getX(), y = p.getY(), z = p.getZ();

        for (int arm = 0; arm < 3; arm++) {
            double a = k * 0.45 + arm * 2.094;
            double rad = 4.0 * prog;
            w.spawnParticles(ParticleTypes.FLAME, x + Math.cos(a) * rad, y + 0.2 + k * 0.05, z + Math.sin(a) * rad,
                    2, 0.05, 0.05, 0.05, 0.0);
        }
        for (double h = 0; h < Math.min(k * 0.25, 8); h += 0.8) {
            w.spawnParticles(ParticleTypes.FLAME, x, y + h, z, 3, 0.3, 0.1, 0.3, 0.02);
        }
        w.spawnParticles(ParticleTypes.SOUL_FIRE_FLAME, x, y + 1.0, z, 3, 0.3, 0.8, 0.3, 0.02);
        if (k % 8 == 0) snd(w, x, y, z, SoundEvents.ENTITY_BLAZE_BURN, 1.5f, 0.6f + k * 0.015f);

        if (st.introTicks == 1) nova(p, w);
    }

    static void nova(ServerPlayerEntity p, ServerWorld w) {
        double x = p.getX(), y = p.getY(), z = p.getZ();
        snd(w, x, y, z, SoundEvents.ENTITY_LIGHTNING_BOLT_THUNDER, 4.0f, 0.8f);
        snd(w, x, y, z, SoundEvents.ENTITY_GENERIC_EXPLODE, 2.0f, 0.7f);
        w.spawnParticles(ParticleTypes.EXPLOSION_EMITTER, x, y + 1.0, z, 2, 0.5, 0.5, 0.5, 0);
        w.spawnParticles(ParticleTypes.FLASH, x, y + 1.0, z, 1, 0, 0, 0, 0);
        for (int r = 1; r <= 4; r++) {
            ring(w, ParticleTypes.FLAME, x, y + 0.3, z, r * 1.6, 36 + r * 8, 0.08);
        }
        w.spawnParticles(ParticleTypes.FLAME, x, y + 1.0, z, 120, 2, 2, 2, 0.2);

        List<Entity> near = w.getOtherEntities(p, p.getBoundingBox().expand(7),
                e -> e instanceof LivingEntity && e.isAlive());
        for (Entity e : near) {
            e.damage(w.getDamageSources().playerAttack(p), 8.0f);
            e.setOnFireFor(8);
            if (e instanceof LivingEntity le) {
                le.takeKnockback(1.5, p.getX() - le.getX(), p.getZ() - le.getZ());
            }
        }
    }

    static void auraTick(ServerPlayerEntity p, ServerWorld w) {
        long t = w.getTime();
        double x = p.getX(), y = p.getY(), z = p.getZ();
        w.spawnParticles(ParticleTypes.FLAME, x, y + 1.0, z, 10, 0.45, 0.9, 0.45, 0.02);
        w.spawnParticles(ParticleTypes.SOUL_FIRE_FLAME, x, y + 1.0, z, 2, 0.4, 0.8, 0.4, 0.01);
        for (int i = 0; i < 2; i++) {
            double ang = t * 0.35 + i * Math.PI;
            w.spawnParticles(ParticleTypes.FLAME, x + Math.cos(ang) * 1.1, y + 0.3 + (t % 20) / 20.0 * 1.6,
                    z + Math.sin(ang) * 1.1, 1, 0, 0, 0, 0);
        }
        w.spawnParticles(ParticleTypes.FLAME, x, y + 0.1, z, 6, 0.3, 0.05, 0.3, 0.03);
        if (t % 2 == 0) wings(p, w, t);
    }

    static void endTransformEffects(ServerPlayerEntity p) {
        p.removeStatusEffect(StatusEffects.FIRE_RESISTANCE);
        p.removeStatusEffect(StatusEffects.STRENGTH);
        p.removeStatusEffect(StatusEffects.SPEED);
        p.removeStatusEffect(StatusEffects.RESISTANCE);
        p.removeStatusEffect(StatusEffects.JUMP_BOOST);
        p.removeStatusEffect(StatusEffects.REGENERATION);
        p.removeStatusEffect(StatusEffects.GLOWING);
    }

    static void endAll(ServerPlayerEntity p, State st) {
        stopFlight(p, st);
        st.beamTicks = 0;
        st.introTicks = 0;
        st.blastCharge = 0;
        st.igniteTicks = 0;
        st.takeoffTicks = 0;
        if (st.transformTicks > 0) {
            st.transformTicks = 0;
            endTransformEffects(p);
        }
    }
}
