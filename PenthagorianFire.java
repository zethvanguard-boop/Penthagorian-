package com.penthagorian;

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
import net.minecraft.particle.ParticleTypes;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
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
 * Penthagorian: Fire Hero
 * /firehero toggles the powers.
 * Keys: F flight, X blast, C beam, R meteor, V transformation.
 * Or hold a FIRE CHARGE:
 *   right-click        = use the selected ability
 *   sneak + right-click = switch ability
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
        final long[] ready = new long[5];
    }

    static final class Meteor {
        ServerWorld world;
        UUID owner;
        double x, z, groundY;
        int delay;
    }

    static final Map<UUID, State> STATES = new HashMap<>();
    static final List<Meteor> METEORS = new ArrayList<>();
    static final Random RNG = new Random();

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                dispatcher.register(CommandManager.literal("firehero").executes(ctx -> {
                    ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
                    State st = state(p);
                    st.hero = !st.hero;
                    if (!st.hero) endAll(p, st);
                    say(p, st.hero
                            ? "Fire Hero ON! Fire charge: click = ability, sneak+click = switch"
                            : "Fire Hero OFF");
                    return 1;
                })));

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

        // While transformed, your hits set enemies on fire
        AttackEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
            if (!world.isClient()) {
                State st = STATES.get(player.getUuid());
                if (st != null && st.hero && st.transformTicks > 0) entity.setOnFireFor(6);
            }
            return ActionResult.PASS;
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
                if (st.flying) flightTick(p, w);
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
                        say(p, "Transformation ended");
                    }
                }
            }
            meteorTick();
        });
    }

    // ---------- helpers ----------

    static State state(ServerPlayerEntity p) {
        return STATES.computeIfAbsent(p.getUuid(), k -> new State());
    }

    static void say(ServerPlayerEntity p, String text) {
        p.sendMessage(Text.literal(text), true);
    }

    static void trigger(ServerPlayerEntity p, State st) {
        if (p.isSneaking()) {
            st.selected = (st.selected + 1) % NAMES.length;
            say(p, "[Fire] " + NAMES[st.selected] + " (" + (st.selected + 1) + "/" + NAMES.length + ")");
        } else {
            activate(p, st);
        }
    }

    static void activate(ServerPlayerEntity p, State st) {
        activate(p, st, st.selected);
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
                Vec3d eye = p.getEyePos();
                Vec3d dir = p.getRotationVec(1.0f);
                FireballEntity fb = new FireballEntity(w, p, dir.x, dir.y, dir.z, strong ? 4 : 2);
                fb.setPosition(eye.x + dir.x * 1.5, eye.y - 0.2 + dir.y * 1.5, eye.z + dir.z * 1.5);
                w.spawnEntity(fb);
                w.spawnParticles(ParticleTypes.FLAME, eye.x + dir.x * 1.2, eye.y - 0.2 + dir.y * 1.2,
                        eye.z + dir.z * 1.2, 40, 0.3, 0.3, 0.3, 0.06);
                w.playSound(null, p.getX(), p.getY(), p.getZ(), SoundEvents.ENTITY_BLAZE_SHOOT,
                        SoundCategory.PLAYERS, 1.2f, 0.7f);
                st.ready[1] = now + 30;
            }
            case 2 -> {
                st.beamTicks = 40;
                w.playSound(null, p.getX(), p.getY(), p.getZ(), SoundEvents.ENTITY_BLAZE_SHOOT,
                        SoundCategory.PLAYERS, 1.5f, 0.5f);
                st.ready[2] = now + 80;
            }
            case 3 -> {
                HitResult hit = p.raycast(50, 1.0f, false);
                Vec3d target = hit.getPos();
                for (int i = 0; i < 6; i++) {
                    Meteor m = new Meteor();
                    m.world = w;
                    m.owner = p.getUuid();
                    m.x = target.x + (RNG.nextDouble() * 8 - 4);
                    m.z = target.z + (RNG.nextDouble() * 8 - 4);
                    m.groundY = target.y;
                    m.delay = 10 + i * 6;
                    METEORS.add(m);
                }
                w.playSound(null, p.getX(), p.getY(), p.getZ(), SoundEvents.ENTITY_GENERIC_EXPLODE,
                        SoundCategory.PLAYERS, 0.6f, 1.6f);
                st.ready[3] = now + 200;
            }
            case 4 -> {
                if (strong) {
                    say(p, "Already transformed!");
                    return;
                }
                st.introTicks = 20;
                st.transformTicks = 600;
                p.addStatusEffect(new StatusEffectInstance(StatusEffects.FIRE_RESISTANCE, 620, 0, false, false));
                p.addStatusEffect(new StatusEffectInstance(StatusEffects.STRENGTH, 620, 1, false, false));
                p.addStatusEffect(new StatusEffectInstance(StatusEffects.SPEED, 620, 1, false, false));
                w.playSound(null, p.getX(), p.getY(), p.getZ(), SoundEvents.ENTITY_BLAZE_SHOOT,
                        SoundCategory.PLAYERS, 1.5f, 0.4f);
                say(p, "FIRE FORM!");
                st.ready[4] = now + 1200;
            }
            default -> { }
        }
    }

    // ---------- flight ----------

    static void startFlight(ServerPlayerEntity p, State st) {
        if (p.isCreative() || p.isSpectator()) {
            say(p, "You can already fly in this mode");
            return;
        }
        st.flying = true;
        p.getAbilities().allowFlying = true;
        p.getAbilities().flying = true;
        p.getAbilities().setFlySpeed(0.12f);
        p.sendAbilitiesUpdate();
        say(p, "Fire Flight on - click again to land");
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

    static void flightTick(ServerPlayerEntity p, ServerWorld w) {
        p.fallDistance = 0;
        w.spawnParticles(ParticleTypes.FLAME, p.getX(), p.getY() + 0.2, p.getZ(), 6, 0.25, 0.1, 0.25, 0.02);
        w.spawnParticles(ParticleTypes.SMOKE, p.getX(), p.getY() + 0.3, p.getZ(), 2, 0.2, 0.1, 0.2, 0.01);
    }

    // ---------- beam ----------

    static void beamTick(ServerPlayerEntity p, ServerWorld w, State st) {
        boolean strong = st.transformTicks > 0;
        Vec3d eye = p.getEyePos();
        Vec3d dir = p.getRotationVec(1.0f);
        Vec3d start = eye.add(dir.multiply(0.8)).add(0, -0.25, 0);
        double max = strong ? 40 : 28;
        Vec3d end = start.add(dir.multiply(max));

        BlockHitResult bh = w.raycast(new RaycastContext(start, end,
                RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, p));
        boolean hitBlock = bh.getType() == HitResult.Type.BLOCK;
        if (hitBlock) end = bh.getPos();

        double len = start.distanceTo(end);
        int step = 0;
        for (double d = 0; d < len; d += 0.6) {
            Vec3d pt = start.add(dir.multiply(d));
            w.spawnParticles(ParticleTypes.FLAME, pt.x, pt.y, pt.z, 2, 0.08, 0.08, 0.08, 0.0);
            if (step % 2 == 0) {
                w.spawnParticles(ParticleTypes.SMALL_FLAME, pt.x, pt.y, pt.z, 1, 0.15, 0.15, 0.15, 0.0);
            }
            step++;
        }

        if (hitBlock) {
            w.spawnParticles(ParticleTypes.LAVA, end.x, end.y, end.z, 3, 0.3, 0.3, 0.3, 0.0);
            w.spawnParticles(ParticleTypes.FLAME, end.x, end.y, end.z, 12, 0.4, 0.4, 0.4, 0.05);
        }

        if (st.beamTicks % 5 == 0) {
            Box box = new Box(start, end).expand(1.0);
            final Vec3d s = start;
            final Vec3d e = end;
            List<Entity> found = w.getOtherEntities(p, box, ent -> ent instanceof LivingEntity && ent.isAlive());
            for (Entity ent : found) {
                if (ent.getBoundingBox().expand(0.3).raycast(s, e).isPresent()) {
                    ent.damage(w.getDamageSources().playerAttack(p), strong ? 8.0f : 5.0f);
                    ent.setOnFireFor(6);
                }
            }
        }

        if (hitBlock && st.beamTicks % 10 == 0) {
            BlockPos fp = bh.getBlockPos().offset(bh.getSide());
            if (w.getBlockState(fp).isAir() && w.getGameRules().getBoolean(GameRules.DO_FIRE_TICK)) {
                w.setBlockState(fp, AbstractFireBlock.getState(w, fp));
            }
        }

        if (st.beamTicks % 8 == 0) {
            w.playSound(null, p.getX(), p.getY(), p.getZ(), SoundEvents.ENTITY_BLAZE_BURN,
                    SoundCategory.PLAYERS, 1.0f, 1.0f);
        }
    }

    // ---------- meteors ----------

    static void meteorTick() {
        Iterator<Meteor> it = METEORS.iterator();
        while (it.hasNext()) {
            Meteor m = it.next();
            if (m.delay > 0) {
                m.delay--;
                // warning glow where it will land
                m.world.spawnParticles(ParticleTypes.FLAME, m.x, m.groundY + 0.2, m.z, 3, 0.4, 0.05, 0.4, 0.01);
                continue;
            }
            ServerPlayerEntity owner = m.world.getServer().getPlayerManager().getPlayer(m.owner);
            if (owner != null) {
                double y = Math.min(m.groundY + 28, m.world.getTopY() - 2);
                FireballEntity fb = new FireballEntity(m.world, owner, 0, -1, 0, 2);
                fb.setPosition(m.x, y, m.z);
                m.world.spawnEntity(fb);
            }
            it.remove();
        }
    }

    // ---------- transformation ----------

    static void introTick(ServerPlayerEntity p, ServerWorld w, State st) {
        int k = 20 - st.introTicks;
        double r = 0.3 + k * 0.25;
        for (int i = 0; i < 24; i++) {
            double a = i * Math.PI * 2 / 24;
            w.spawnParticles(ParticleTypes.FLAME,
                    p.getX() + Math.cos(a) * r, p.getY() + 0.1 + k * 0.08, p.getZ() + Math.sin(a) * r,
                    1, 0, 0.05, 0, 0.02);
        }
        w.spawnParticles(ParticleTypes.LAVA, p.getX(), p.getY() + k * 0.1, p.getZ(), 1, 0.3, 0.2, 0.3, 0);
        if (k == 19) {
            w.spawnParticles(ParticleTypes.EXPLOSION, p.getX(), p.getY() + 1, p.getZ(), 3, 0.5, 0.5, 0.5, 0);
        }
    }

    static void auraTick(ServerPlayerEntity p, ServerWorld w) {
        for (int i = 0; i < 3; i++) {
            w.spawnParticles(ParticleTypes.FLAME,
                    p.getX() + (RNG.nextDouble() - 0.5) * 0.9,
                    p.getY() + RNG.nextDouble() * 1.9,
                    p.getZ() + (RNG.nextDouble() - 0.5) * 0.9,
                    1, 0, 0.1, 0, 0.01);
        }
        w.spawnParticles(ParticleTypes.SMALL_FLAME, p.getX(), p.getY() + 1.0, p.getZ(), 2, 0.4, 0.8, 0.4, 0.0);
    }

    static void endTransformEffects(ServerPlayerEntity p) {
        p.removeStatusEffect(StatusEffects.FIRE_RESISTANCE);
        p.removeStatusEffect(StatusEffects.STRENGTH);
        p.removeStatusEffect(StatusEffects.SPEED);
    }

    static void endAll(ServerPlayerEntity p, State st) {
        stopFlight(p, st);
        st.beamTicks = 0;
        st.introTicks = 0;
        if (st.transformTicks > 0) {
            st.transformTicks = 0;
            endTransformEffects(p);
        }
    }
}
