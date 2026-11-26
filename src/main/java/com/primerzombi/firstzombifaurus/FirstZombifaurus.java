package com.primerzombi.firstzombifaurus;

import com.mojang.logging.LogUtils;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.BlockParticleOption;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerBossEvent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.util.Mth;
import net.minecraft.world.BossEvent;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.AreaEffectCloud;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.EntityJoinLevelEvent;
import net.minecraftforge.event.entity.living.LivingHurtEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.server.ServerLifecycleHooks;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

/**
 * El Primer Zombifaurus - incursiones (Forge 1.20.1).
 * Los numeros que quieras cambiar estan en el bloque CONFIGURACION.
 */
@Mod(FirstZombifaurus.MODID)
@Mod.EventBusSubscriber(modid = FirstZombifaurus.MODID)
public class FirstZombifaurus {
    public static final String MODID = "firstzombifaurus";
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final ResourceLocation MOB_ID = new ResourceLocation("prehistoricexploration", "zombifaurus");
    private static final String TAG = "fz_raid";
    private static final Random RANDOM = new Random();

    // ======================= CONFIGURACION =======================
    // Ticks: 20 = 1 segundo. Un dia de Minecraft = 24000 ticks.

    // --- Horario por dia de la aventura ---
    static final int DAYS_PHASE1 = 3;               // dias 1-3: 2 salidas por dia
    static final int DAYS_PHASE2 = 6;               // dias 4-6: 1 salida por dia; del 7 en adelante: 1 salida larga
    static final long DURATION_PHASE1 = 30 * 20L;   // 30 segundos
    static final long DURATION_PHASE2 = 60 * 20L;   // 60 segundos
    static final long DURATION_PHASE3 = 120 * 20L;  // 2 minutos

    // La duracion empieza a contar cuando el dino llega cerca del jugador
    // (si no, con 30 s se le iria casi todo el tiempo caminando 150 bloques).
    static final double ARRIVAL_RADIUS = 30.0;
    static final long ARRIVAL_TIMEOUT = 120 * 20L;  // si en 2 min no llega, empieza a contar igual

    // --- Aparicion ---
    static final double SPAWN_DIST = 150.0;         // minimo de distancia al jugador

    // --- Vida / velocidad ---
    static final double MAX_HP = 10000.0;
    static final double REGEN_PER_TICK = 1.0;
    static final double WALK_SPEED = 0.215;         // bloques/tick = jugador caminando
    static final double SPRINT_SPEED = 0.28;        // bloques/tick = jugador corriendo

    // --- Dano al jugador: 2 a 4 puntos = 1 a 2 corazones ---
    static final float PLAYER_HIT_MIN = 2.0f;
    static final float PLAYER_HIT_MAX = 4.0f;
    static final float PLAYER_HIT_CAP = 4.0f;       // tope para cualquier golpe directo del dino
    static final int HIT_COOLDOWN = 25;
    static final double HIT_REACH = 2.6;

    // --- Acido ---
    static final float SPIT_DAMAGE = 2.0f;          // 1 corazon + veneno (el veneno nunca mata)
    static final double SPIT_MIN_DIST = 6.0, SPIT_MAX_DIST = 40.0;
    static final double CLOUD_TRIGGER_DIST = 7.0;   // nube de acido si te le acercas a menos de esto
    static final float CLOUD_RADIUS = 6.0f;

    // --- Base protegida: 75 de radio = 150 de diametro alrededor de la cama ---
    static final double PROTECT_RADIUS = 75.0;
    // =============================================================

    private enum Phase { EMERGING, ACTIVE, SINKING }

    private static final TicketType<ChunkPos> TICKET =
            TicketType.create("fz_raid", Comparator.comparingLong(ChunkPos::toLong), 100);

    private static class Glob { Vec3 pos; Vec3 vel; int life = 60; }

    private static Mob raidMob = null;
    private static ServerPlayer raidTarget = null;
    private static ServerBossEvent bar = null;
    private static Phase phase = Phase.EMERGING;
    private static long spawnTime, timerStart, duration;
    private static double emergeY, sinkY;
    private static int hitCooldown, spitCooldown, cloudCooldown;
    private static final List<Glob> globs = new ArrayList<>();

    // ---------- datos guardados: plan del dia ----------
    static class Data extends SavedData {
        int day = -1;
        String starts = "";
        int done = 0;

        static Data load(CompoundTag t) {
            Data d = new Data();
            d.day = t.getInt("day");
            d.starts = t.getString("starts");
            d.done = t.getInt("done");
            return d;
        }

        @Override
        public CompoundTag save(CompoundTag t) {
            t.putInt("day", day);
            t.putString("starts", starts);
            t.putInt("done", done);
            return t;
        }

        static Data get(ServerLevel level) {
            return level.getDataStorage().computeIfAbsent(Data::load, Data::new, "firstzombifaurus_plan_v3");
        }
    }

    static long durationFor(int day) {
        if (day <= DAYS_PHASE1) return DURATION_PHASE1;
        if (day <= DAYS_PHASE2) return DURATION_PHASE2;
        return DURATION_PHASE3;
    }

    static int rand(int a, int b) { return a + RANDOM.nextInt(b - a + 1); }

    // ---------- tick principal ----------
    @SubscribeEvent
    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        if (server == null) return;
        try {
            if (raidMob != null) raidTick(server);
            else if (server.getTickCount() % 20 == 0) checkSchedule(server);
        } catch (Throwable t) {
            LOGGER.error("[Zombifaurus] Error en la incursion", t);
            endRaid();
        }
    }

    private static void checkSchedule(MinecraftServer server) {
        ServerLevel ow = server.overworld();
        Data data = Data.get(ow);
        long dayTime = ow.getDayTime();
        int day = (int) (dayTime / 24000L) + 1;
        int tod = (int) (dayTime % 24000L);

        if (data.day != day) { // dia nuevo: armar el plan
            int[] plan = day <= DAYS_PHASE1
                    ? new int[]{rand(1000, 11000), rand(13000, 22000)}
                    : new int[]{rand(1000, 22000)};
            StringBuilder sb = new StringBuilder();
            int skipped = 0;
            for (int s : plan) {
                if (sb.length() > 0) sb.append(',');
                sb.append(s);
                if (s < tod) skipped++; // horas que ya pasaron al cargar a mitad de dia: se saltan
            }
            data.day = day; data.starts = sb.toString(); data.done = skipped;
            data.setDirty();
        }

        String[] parts = data.starts.isEmpty() ? new String[0] : data.starts.split(",");
        if (data.done >= parts.length) return;
        if (tod < Integer.parseInt(parts[data.done])) return;

        var players = new ArrayList<ServerPlayer>();
        for (ServerPlayer p : server.getPlayerList().getPlayers())
            if (p.level().dimension() == Level.OVERWORLD && !p.isSpectator() && p.isAlive()) players.add(p);
        if (players.isEmpty()) return;

        startRaid(players.get(RANDOM.nextInt(players.size())), durationFor(day));
        data.done++;
        data.setDirty();
    }

    // ---------- aparicion: bajo tierra, a 150+ bloques ----------
    public static boolean startRaid(ServerPlayer player, long dur) {
        if (raidMob != null) return false;
        ServerLevel level = player.serverLevel();
        EntityType<?> type = ForgeRegistries.ENTITY_TYPES.getValue(MOB_ID);
        if (type == null) {
            LOGGER.error("[Zombifaurus] No encuentro el mob {}. Esta instalado Prehistoric Exploration?", MOB_ID);
            return false;
        }

        double baseAngle = Math.toRadians(player.getYRot()) + Math.PI; // detras del jugador
        int sx = 0, sz = 0, groundY = 0;
        boolean found = false;
        MinecraftServer server = level.getServer();
        for (int i = 0; i < 12 && !found; i++) {
            double ang = baseAngle + Math.toRadians((RANDOM.nextDouble() - 0.5) * 90.0 + (i * 30.0));
            double dist = SPAWN_DIST + RANDOM.nextDouble() * 20.0;
            sx = (int) Math.floor(player.getX() - Math.sin(ang) * dist);
            sz = (int) Math.floor(player.getZ() + Math.cos(ang) * dist);
            if (isProtected(server, level, new BlockPos(sx, (int) player.getY(), sz))) continue;
            level.getChunk(sx >> 4, sz >> 4); // fuerza la carga del chunk
            groundY = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, sx, sz);
            found = true;
        }
        if (!found) {
            LOGGER.warn("[Zombifaurus] No hay un punto de aparicion fuera de la zona protegida.");
            return false;
        }

        Entity e = type.create(level);
        if (!(e instanceof Mob mob)) {
            LOGGER.error("[Zombifaurus] El mob {} no es un Mob normal.", MOB_ID);
            return false;
        }
        emergeY = groundY;
        double startY = groundY - (Math.ceil(mob.getBbHeight()) + 2);
        mob.moveTo(sx + 0.5, startY, sz + 0.5, 0f, 0f);
        try {
            mob.finalizeSpawn(level, level.getCurrentDifficultyAt(mob.blockPosition()), MobSpawnType.EVENT, null, null);
        } catch (Throwable t) {
            LOGGER.warn("[Zombifaurus] finalizeSpawn fallo (se ignora): {}", t.toString());
        }
        setBase(mob.getAttribute(Attributes.MAX_HEALTH), MAX_HP);
        setBase(mob.getAttribute(Attributes.MOVEMENT_SPEED), WALK_SPEED);
        setBase(mob.getAttribute(Attributes.FOLLOW_RANGE), 400.0);
        setBase(mob.getAttribute(Attributes.KNOCKBACK_RESISTANCE), 1.0);
        setBase(mob.getAttribute(Attributes.ATTACK_DAMAGE), PLAYER_HIT_MAX);
        mob.setHealth((float) MAX_HP);
        mob.addTag(TAG);
        mob.setPersistenceRequired();
        mob.noPhysics = true;      // sube atravesando la tierra
        mob.setNoGravity(true);

        // IMPORTANTE: registrar el estado antes de addFreshEntity (onJoin borra dinos huerfanos)
        raidMob = mob;
        raidTarget = player;
        phase = Phase.EMERGING;
        spawnTime = level.getGameTime();
        timerStart = -1L;
        duration = dur;
        hitCooldown = 40; spitCooldown = 80; cloudCooldown = 0;
        globs.clear();

        ChunkPos cp = new ChunkPos(mob.blockPosition());
        level.getChunkSource().addRegionTicket(TICKET, cp, 3, cp);
        level.addFreshEntity(mob);

        bar = new ServerBossEvent(Component.literal("El Primer Zombifaurus"),
                BossEvent.BossBarColor.GREEN, BossEvent.BossBarOverlay.NOTCHED_10);
        bar.setProgress(1.0f);
        LOGGER.info("[Zombifaurus] Incursion en ({}, {}, {}) para {}", sx, groundY, sz, player.getName().getString());
        return true;
    }

    private static void setBase(AttributeInstance inst, double v) {
        if (inst != null) inst.setBaseValue(v);
    }

    private static void endRaid() {
        if (raidMob != null && raidMob.isAlive()) raidMob.discard();
        if (bar != null) bar.removeAllPlayers();
        raidMob = null; raidTarget = null; bar = null;
        globs.clear();
    }

    private static void beginSink(Mob mob) {
        phase = Phase.SINKING;
        mob.noPhysics = true;
        mob.setNoGravity(true);
        sinkY = mob.getY() - (mob.getBbHeight() + 2.0);
        if (bar != null) bar.removeAllPlayers();
        globs.clear();
    }

    // ---------- cada tick de la incursion ----------
    private static void raidTick(MinecraftServer server) {
        Mob mob = raidMob;
        ServerPlayer player = raidTarget;
        if (mob.isRemoved() || !mob.isAlive()) { endRaid(); return; } // lo mataron
        ServerLevel level = (ServerLevel) mob.level();
        long now = level.getGameTime();

        boolean playerOk = player != null && server.getPlayerList().getPlayer(player.getUUID()) == player
                && player.level() == level && !player.isSpectator();
        if (!playerOk && phase != Phase.SINKING) beginSink(mob);

        if (now % 20 == 0) {
            ChunkPos cp = mob.chunkPosition();
            level.getChunkSource().addRegionTicket(TICKET, cp, 3, cp);
            if (bar != null && phase != Phase.SINKING) {
                for (ServerPlayer p : level.players()) {
                    if (p.distanceToSqr(mob) < 300.0 * 300.0) bar.addPlayer(p);
                    else bar.removePlayer(p);
                }
            }
        }
        if (bar != null) bar.setProgress(Mth.clamp(mob.getHealth() / mob.getMaxHealth(), 0f, 1f));
        if (mob.getHealth() < mob.getMaxHealth()) mob.heal((float) REGEN_PER_TICK);
        mob.fallDistance = 0;

        switch (phase) {
            case EMERGING -> emerge(mob, level, now);
            case ACTIVE -> active(server, mob, player, level, now);
            case SINKING -> sink(mob, level, now);
        }
    }

    private static void dirtFx(ServerLevel level, Mob mob, double y, long now) {
        if (now % 3 != 0) return;
        BlockState below = level.getBlockState(BlockPos.containing(mob.getX(), y - 1, mob.getZ()));
        if (below.isAir()) below = Blocks.DIRT.defaultBlockState();
        level.sendParticles(new BlockParticleOption(ParticleTypes.BLOCK, below),
                mob.getX(), y + 0.2, mob.getZ(), 25, 1.2, 0.3, 1.2, 0.1);
        if (now % 12 == 0)
            level.playSound(null, mob.blockPosition(), SoundEvents.GRAVEL_BREAK, SoundSource.HOSTILE, 3.0f, 0.5f);
    }

    // ---------- sube desde debajo de la tierra ----------
    private static void emerge(Mob mob, ServerLevel level, long now) {
        mob.setDeltaMovement(0, 0.1, 0);
        dirtFx(level, mob, emergeY, now);
        if (mob.getY() >= emergeY - 0.05) {
            mob.setPos(mob.getX(), emergeY, mob.getZ());
            mob.noPhysics = false;
            mob.setNoGravity(false);
            mob.setDeltaMovement(Vec3.ZERO);
            phase = Phase.ACTIVE;
            spawnTime = now; // el tiempo de llegada cuenta desde que sale
        }
    }

    // ---------- se esconde bajo tierra y desaparece ----------
    private static void sink(Mob mob, ServerLevel level, long now) {
        mob.setDeltaMovement(0, -0.1, 0);
        dirtFx(level, mob, mob.getY() + mob.getBbHeight(), now);
        if (mob.getY() <= sinkY) endRaid();
    }

    // ---------- fase activa: perseguir, romper, acido ----------
    private static void active(MinecraftServer server, Mob mob, ServerPlayer player, ServerLevel level, long now) {
        double speed = player.isSprinting() ? SPRINT_SPEED : WALK_SPEED;
        setBase(mob.getAttribute(Attributes.MOVEMENT_SPEED), speed);
        mob.setTarget(player);
        mob.getNavigation().stop();

        Vec3 to = player.position().subtract(mob.position());
        Vec3 flat = new Vec3(to.x, 0, to.z);
        double dist = flat.length();
        Vec3 dir = dist > 0.001 ? flat.scale(1.0 / dist) : Vec3.ZERO;

        if (dist > 1.8) {
            Vec3 v = mob.getDeltaMovement();
            mob.setDeltaMovement(dir.x * speed, v.y, dir.z * speed);
            float yaw = (float) Math.toDegrees(Math.atan2(-dir.x, dir.z));
            mob.setYRot(yaw); mob.yBodyRot = yaw; mob.yHeadRot = yaw;
            if (mob.onGround() && mob.horizontalCollision) {
                Vec3 vv = mob.getDeltaMovement();
                mob.setDeltaMovement(vv.x, 0.55, vv.z);
            }
        }

        // el reloj de duracion empieza cuando llega cerca (o por tiempo limite)
        if (timerStart < 0 && (mob.distanceTo(player) <= ARRIVAL_RADIUS || now - spawnTime >= ARRIVAL_TIMEOUT))
            timerStart = now;
        if (timerStart >= 0 && now - timerStart >= duration) { beginSink(mob); return; }

        breakBlocksAhead(server, mob, dir);
        killNearby(mob);

        // golpe controlado: 1-2 corazones
        if (hitCooldown > 0) hitCooldown--;
        if (hitCooldown == 0 && mob.distanceTo(player) <= mob.getBbWidth() / 2.0 + HIT_REACH) {
            float dmg = PLAYER_HIT_MIN + RANDOM.nextFloat() * (PLAYER_HIT_MAX - PLAYER_HIT_MIN);
            player.hurt(mob.damageSources().mobAttack(mob), dmg);
            hitCooldown = HIT_COOLDOWN;
        }

        // escupir acido
        if (spitCooldown > 0) spitCooldown--;
        double d3 = mob.distanceTo(player);
        if (spitCooldown == 0 && d3 >= SPIT_MIN_DIST && d3 <= SPIT_MAX_DIST && mob.hasLineOfSight(player)) {
            Vec3 mouth = mob.getEyePosition().add(dir.x * mob.getBbWidth() / 2.0, -0.2, dir.z * mob.getBbWidth() / 2.0);
            Glob g = new Glob();
            g.pos = mouth;
            g.vel = player.getEyePosition().subtract(mouth).normalize().scale(1.1);
            globs.add(g);
            level.playSound(null, mob.blockPosition(), SoundEvents.LLAMA_SPIT, SoundSource.HOSTILE, 2.0f, 0.6f);
            spitCooldown = 50 + RANDOM.nextInt(50);
        }
        updateGlobs(mob, player, level);

        // nube de acido alrededor: si te le acercas, o si lo estan golpeando
        if (cloudCooldown > 0) cloudCooldown--;
        boolean cornered = d3 < CLOUD_TRIGGER_DIST;
        boolean beingHit = mob.hurtTime > 0 && RANDOM.nextInt(4) == 0;
        if (cloudCooldown == 0 && (cornered || beingHit)) {
            makeCloud(level, mob, mob.position(), CLOUD_RADIUS, 120, 1);
            cloudCooldown = 400;
        }
    }

    private static void makeCloud(ServerLevel level, Mob owner, Vec3 at, float radius, int ticks, int amp) {
        AreaEffectCloud c = new AreaEffectCloud(level, at.x, at.y, at.z);
        c.setOwner(owner);
        c.setRadius(radius);
        c.setDuration(ticks);
        c.setRadiusPerTick(-radius / ticks);
        c.addEffect(new MobEffectInstance(MobEffects.POISON, 100, amp)); // el veneno no mata
        level.addFreshEntity(c);
    }

    private static void updateGlobs(Mob mob, ServerPlayer player, ServerLevel level) {
        for (int i = globs.size() - 1; i >= 0; i--) {
            Glob g = globs.get(i);
            g.pos = g.pos.add(g.vel);
            g.life--;
            level.sendParticles(ParticleTypes.ITEM_SLIME, g.pos.x, g.pos.y, g.pos.z, 4, 0.1, 0.1, 0.1, 0.0);
            boolean remove = g.life <= 0;
            if (player.getBoundingBox().inflate(0.4).contains(g.pos)) {
                player.hurt(mob.damageSources().indirectMagic(mob, mob), SPIT_DAMAGE);
                player.addEffect(new MobEffectInstance(MobEffects.POISON, 100, 0));
                remove = true;
            } else {
                BlockPos bp = BlockPos.containing(g.pos);
                if (!level.getBlockState(bp).getCollisionShape(level, bp).isEmpty()) {
                    level.sendParticles(ParticleTypes.ITEM_SLIME, g.pos.x, g.pos.y, g.pos.z, 20, 0.4, 0.4, 0.4, 0.05);
                    makeCloud(level, mob, g.pos, 2.0f, 60, 0);
                    remove = true;
                }
            }
            if (remove) globs.remove(i);
        }
    }

    // ---------- rompe SOLO lo que tiene delante (no el suelo) ----------
    private static void breakBlocksAhead(MinecraftServer server, Mob mob, Vec3 dir) {
        if (dir == Vec3.ZERO) return;
        ServerLevel level = (ServerLevel) mob.level();
        AABB body = mob.getBoundingBox();
        // el volumen del propio dino, desplazado hacia adelante; empieza 0.3 sobre los pies = nunca toca el suelo
        AABB box = new AABB(body.minX, body.minY + 0.3, body.minZ, body.maxX, body.maxY - 0.01, body.maxZ)
                .move(dir.x * 1.0, 0, dir.z * 1.0);
        BlockPos min = BlockPos.containing(box.minX, box.minY, box.minZ);
        BlockPos max = BlockPos.containing(box.maxX, box.maxY, box.maxZ);
        int count = 0;
        for (BlockPos p : BlockPos.betweenClosed(min, max)) {
            if (count > 600) break;
            BlockState st = level.getBlockState(p);
            if (st.isAir() || !st.getFluidState().isEmpty()) continue;
            if (st.getDestroySpeed(level, p) < 0) continue; // bedrock y similares
            if (isProtected(server, level, p)) continue;
            level.destroyBlock(p, false);
            count++;
        }
    }

    // ---------- zona protegida alrededor de la cama de cada jugador ----------
    public static boolean isProtected(MinecraftServer server, ServerLevel level, BlockPos pos) {
        double r2 = PROTECT_RADIUS * PROTECT_RADIUS;
        boolean any = false;
        for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
            any = true;
            BlockPos c = sp.getRespawnPosition();
            if (c == null || sp.getRespawnDimension() != level.dimension()) c = level.getSharedSpawnPos();
            double dx = pos.getX() - c.getX(), dz = pos.getZ() - c.getZ();
            if (dx * dx + dz * dz <= r2) return true; // cilindro: incluye bajo tierra y en altura
        }
        if (!any) {
            BlockPos c = level.getSharedSpawnPos();
            double dx = pos.getX() - c.getX(), dz = pos.getZ() - c.getZ();
            return dx * dx + dz * dz <= r2;
        }
        return false;
    }

    // ---------- mata de un golpe a todo lo que no sea jugador ----------
    private static void killNearby(Mob mob) {
        if (mob.tickCount % 4 != 0) return;
        AABB area = mob.getBoundingBox().inflate(HIT_REACH);
        for (LivingEntity e : mob.level().getEntitiesOfClass(LivingEntity.class, area,
                x -> x != mob && x.isAlive() && !(x instanceof Player) && !x.getTags().contains(TAG))) {
            e.hurt(mob.damageSources().mobAttack(mob), Float.MAX_VALUE);
            if (e.isAlive()) e.kill();
        }
    }

    // ---------- tope de dano al jugador + inmunidades del dino ----------
    @SubscribeEvent
    public static void onHurt(LivingHurtEvent event) {
        LivingEntity victim = event.getEntity();
        if (victim.getTags().contains(TAG)) {
            var src = event.getSource();
            if (src.is(DamageTypeTags.IS_FALL) || src.is(DamageTypeTags.IS_DROWNING) || src.is(DamageTypes.IN_WALL))
                event.setCanceled(true);
            return;
        }
        if (victim instanceof Player && event.getSource().getEntity() instanceof Mob attacker
                && attacker.getTags().contains(TAG)) {
            if (event.getAmount() > PLAYER_HIT_CAP) event.setAmount(PLAYER_HIT_CAP);
        }
    }

    // ---------- borra dinos huerfanos (por ejemplo tras reiniciar el servidor) ----------
    @SubscribeEvent
    public static void onJoin(EntityJoinLevelEvent event) {
        if (event.getLevel().isClientSide()) return;
        Entity e = event.getEntity();
        if (e.getTags().contains(TAG) && e != raidMob) event.setCanceled(true);
    }

    // ---------- comandos de prueba: /zombifaurus start | stop ----------
    @SubscribeEvent
    public static void onCommands(RegisterCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("zombifaurus")
                .requires(s -> s.hasPermission(2))
                .then(Commands.literal("start").executes(c -> {
                    ServerPlayer p = c.getSource().getPlayerOrException();
                    boolean ok = startRaid(p, DURATION_PHASE2);
                    c.getSource().sendSuccess(() -> Component.literal(ok ? "Incursion iniciada." : "No se pudo iniciar (ya hay una o falta el mod)."), false);
                    return ok ? 1 : 0;
                }))
                .then(Commands.literal("stop").executes(c -> {
                    if (raidMob != null && phase != Phase.SINKING) beginSink(raidMob);
                    c.getSource().sendSuccess(() -> Component.literal("El dino se esconde."), false);
                    return 1;
                })));
    }
}
