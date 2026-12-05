package dev.sundtree;

import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.boss.BarColor;
import org.bukkit.boss.BarStyle;
import org.bukkit.boss.BossBar;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.*;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityCombustEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.FireworkMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.Vector;

import java.io.File;
import java.io.IOException;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.TemporalAdjusters;
import java.util.*;
import java.util.stream.Collectors;

/**
 * SundTree - захват ёлки.
 * Главный босс - Гринч. Помощники - снеговики. Когда у Гринча меньше половины HP - появляются злые снеговики.
 * Модели рисуются через ArmorStand с кастомным item_model на голове (работает и в Java, и в Bedrock через Geyser).
 */
public final class SundTree extends JavaPlugin implements Listener {

    enum State { CLOSED, OPEN, ENDING }

    static final class Boss {
        final Zombie mob;
        final ArmorStand stand;
        final Model model;
        final String role; // grinch | helper | angry
        Boss(Zombie mob, ArmorStand stand, Model model, String role) {
            this.mob = mob; this.stand = stand; this.model = model; this.role = role;
        }
    }

    private State state = State.CLOSED;
    private long openedAtMs;
    private int endingLeft;
    private double grinchMax, grinchHp;
    private boolean angryPhase, grinchDying;
    private long lastWaveMs;
    private int abilityTimer, abilityCounter;

    private final List<Boss> bosses = new ArrayList<>();
    private Boss grinch;
    private ArmorStand treeStand;
    private final List<ArmorStand> holo = new ArrayList<>();
    private BossBar hpBar, tpBar;
    private final Map<UUID, Double> damage = new HashMap<>();
    private final Map<UUID, String> names = new HashMap<>();

    private File dataFile;
    private YamlConfiguration data;
    private NamespacedKey tagKey;

    // ===================================================================== жизненный цикл

    @Override
    public void onEnable() {
        saveDefaultConfig();
        tagKey = new NamespacedKey(this, "tag");
        loadData();
        getServer().getPluginManager().registerEvents(this, this);
        cleanupAll();
        getServer().getScheduler().runTaskTimer(this, this::tick, 40L, 20L);
        getServer().getScheduler().runTaskTimer(this, this::syncModels, 40L, 1L);
        getLogger().info("SundTree включён. Захват ёлки готов.");
    }

    @Override
    public void onDisable() {
        removeAllEntities();
        removeHolo();
        if (hpBar != null) hpBar.removeAll();
        if (tpBar != null) tpBar.removeAll();
        saveData();
    }

    private void loadData() {
        dataFile = new File(getDataFolder(), "data.yml");
        data = YamlConfiguration.loadConfiguration(dataFile);
    }

    private void saveData() {
        try {
            data.save(dataFile);
        } catch (IOException e) {
            getLogger().warning("Не удалось сохранить data.yml: " + e.getMessage());
        }
    }

    /** Удаляет все наши сущности, оставшиеся от прошлого запуска. */
    private void cleanupAll() {
        for (World w : Bukkit.getWorlds()) {
            for (Entity e : w.getEntities()) {
                if (e.getPersistentDataContainer().has(tagKey, PersistentDataType.STRING)) e.remove();
            }
        }
    }

    @EventHandler
    public void onEntitiesLoad(EntitiesLoadEvent e) {
        for (Entity en : e.getEntities()) {
            if (!en.getPersistentDataContainer().has(tagKey, PersistentDataType.STRING)) continue;
            if (isTracked(en)) continue;
            en.remove();
        }
    }

    private boolean isTracked(Entity en) {
        if (holo.contains(en) || en.equals(treeStand)) return true;
        for (Boss b : bosses) if (b.mob.equals(en) || b.stand.equals(en)) return true;
        return false;
    }

    // ===================================================================== расписание

    private ZoneId zone() {
        try {
            return ZoneId.of(getConfig().getString("schedule.timezone", "Europe/Moscow"));
        } catch (Exception e) {
            return ZoneId.of("Europe/Moscow");
        }
    }

    private ZonedDateTime occurrence(ZonedDateTime now, boolean previous) {
        DayOfWeek d;
        LocalTime t;
        try {
            d = DayOfWeek.valueOf(data.getString("schedule.day", getConfig().getString("schedule.day", "SUNDAY")).toUpperCase());
            t = LocalTime.parse(data.getString("schedule.time", getConfig().getString("schedule.time", "17:00")));
        } catch (Exception e) {
            d = DayOfWeek.SUNDAY;
            t = LocalTime.of(17, 0);
        }
        ZonedDateTime c = now.with(previous ? TemporalAdjusters.previousOrSame(d) : TemporalAdjusters.nextOrSame(d))
                .with(t).withSecond(0).withNano(0);
        if (previous && c.isAfter(now)) c = c.minusWeeks(1);
        if (!previous && !c.isAfter(now)) c = c.plusWeeks(1);
        return c;
    }

    private long secondsToOpen() {
        ZonedDateTime now = ZonedDateTime.now(zone());
        return Math.max(0, Duration.between(now, occurrence(now, false)).getSeconds());
    }

    private void scheduleCheck() {
        if (state != State.CLOSED) return;
        ZonedDateTime now = ZonedDateTime.now(zone());
        long pe = occurrence(now, true).toEpochSecond();
        long last = data.getLong("last-scheduled-open", -1);
        if (last < 0) {
            data.set("last-scheduled-open", pe);
            saveData();
            return;
        }
        if (pe > last) {
            data.set("last-scheduled-open", pe);
            saveData();
            long mins = Duration.between(occurrence(now, true), now).toMinutes();
            if (mins <= getConfig().getLong("schedule.catch-up-minutes", 15)) open();
        }
    }

    // ===================================================================== тик

    private void tick() {
        scheduleCheck();
        switch (state) {
            case OPEN: tickOpen(); break;
            case ENDING: tickEnding(); break;
            default: break;
        }
        updateHolo();
    }

    private void tickOpen() {
        long maxMin = getConfig().getLong("max-open-minutes", 120);
        if (maxMin > 0 && System.currentTimeMillis() - openedAtMs > maxMin * 60_000L) {
            broadcastLines("messages.timeout");
            closeEnd();
            return;
        }
        if (grinch == null || !grinch.mob.isValid()) {
            if (!grinchDying) { closeEnd(); }
            return;
        }
        updateHpBar();
        syncBar(hpBar);

        abilityTimer++;
        if (abilityTimer >= getConfig().getInt("grinch.ability-interval-seconds", 9)) {
            abilityTimer = 0;
            doAbility();
        }

        int waveSec = getConfig().getInt("angry.wave-seconds", 25);
        if (angryPhase && waveSec > 0 && (System.currentTimeMillis() - lastWaveMs) / 1000 >= waveSec) {
            lastWaveMs = System.currentTimeMillis();
            if (countRole("angry") < getConfig().getInt("angry.max-alive", 14)) {
                spawnAngry(getConfig().getInt("angry.wave-count", 3));
                broadcast(msg("messages.wave"));
            }
        }
    }

    private void tickEnding() {
        endingLeft--;
        updateTpBar();
        syncBar(tpBar);
        if (endingLeft <= 0) {
            Location c = center();
            if (c != null) {
                double r = getConfig().getDouble("after-kill.teleport-radius", 150);
                for (Player p : c.getWorld().getPlayers()) {
                    if (p.getLocation().distance(c) <= r) toSpawn(p);
                }
            }
            closeEnd();
        }
    }

    // ===================================================================== старт / конец

    private void open() {
        if (state != State.CLOSED) return;
        Location c = center();
        if (c == null) {
            getLogger().warning("Захват ёлки не может начаться: не выбрана локация.");
            Bukkit.getOnlinePlayers().stream().filter(p -> p.hasPermission("sundtree.admin"))
                    .forEach(p -> p.sendMessage(msg("messages.no-location")));
            return;
        }
        removeAllEntities();
        damage.clear();
        names.clear();
        angryPhase = false;
        grinchDying = false;
        abilityTimer = 0;
        abilityCounter = 0;
        openedAtMs = System.currentTimeMillis();
        state = State.OPEN;

        treeStand = spawnStand(c.clone().add(0, modelOffset(Model.TREE), 0), Model.TREE);

        grinchMax = data.getDouble("grinch-health", getConfig().getDouble("grinch.health", 5000));
        grinchHp = grinchMax;
        Location gl = c.clone().add(0, 0, 8);
        grinch = spawnBoss(gl, Model.GRINCH, "grinch", "grinch");

        int n = getConfig().getInt("snowmen.count", 6);
        double r = getConfig().getDouble("snowmen.spawn-radius", 6);
        for (int i = 0; i < n; i++) {
            double ang = 2 * Math.PI * i / Math.max(1, n);
            Location l = gl.clone().add(Math.cos(ang) * r, 0, Math.sin(ang) * r);
            spawnBoss(l, Model.SNOWMAN, "helper", "snowmen");
        }

        if (hpBar != null) hpBar.removeAll();
        hpBar = Bukkit.createBossBar("", BarColor.GREEN, BarStyle.SEGMENTED_10);
        updateHpBar();
        syncBar(hpBar);

        c.getWorld().playSound(c, Sound.ENTITY_WITHER_SPAWN, 2f, 1f);
        broadcastLines("messages.open", "{max}", String.valueOf((long) grinchMax));
        updateHolo();
    }

    private void closeEnd() {
        boolean was = state != State.CLOSED;
        state = State.CLOSED;
        removeAllEntities();
        if (hpBar != null) { hpBar.removeAll(); hpBar = null; }
        if (tpBar != null) { tpBar.removeAll(); tpBar = null; }
        if (was) broadcastLines("messages.closed");
        updateHolo();
    }

    private void removeAllEntities() {
        for (Boss b : bosses) {
            if (b.mob.isValid()) b.mob.remove();
            if (b.stand.isValid()) b.stand.remove();
        }
        bosses.clear();
        grinch = null;
        if (treeStand != null && treeStand.isValid()) treeStand.remove();
        treeStand = null;
    }

    private void toSpawn(Player p) {
        Location s = loadLoc("spawn");
        if (s == null) s = Bukkit.getWorlds().get(0).getSpawnLocation();
        p.teleport(s);
    }

    // ===================================================================== модели и мобы

    private double modelOffset(Model m) {
        return data.getDouble("model-offset." + m.key, m.defaultOffset());
    }

    private float modelYaw(Model m) {
        return (float) data.getDouble("model-yaw." + m.key, 0);
    }

    private ArmorStand spawnStand(Location loc, Model m) {
        return loc.getWorld().spawn(loc, ArmorStand.class, s -> {
            s.setInvisible(true);
            s.setGravity(false);
            s.setMarker(true);
            s.setSilent(true);
            s.setInvulnerable(true);
            s.setBasePlate(false);
            s.setArms(false);
            s.setPersistent(false);
            s.getEquipment().setHelmet(m.item());
            s.getPersistentDataContainer().set(tagKey, PersistentDataType.STRING, "model");
        });
    }

    private static void setAttr(LivingEntity e, Attribute a, double v) {
        AttributeInstance i = e.getAttribute(a);
        if (i != null) i.setBaseValue(v);
    }

    private Boss spawnBoss(Location l, Model m, String role, String sec) {
        ConfigurationSection c = getConfig().getConfigurationSection(sec);
        double hp = c.getDouble("health", 20);
        boolean virtual = role.equals("grinch");
        double realHp = virtual ? 100 : Math.min(hp, 1000);
        String name = color(c.getString("name", ""));
        double dmg = c.getDouble("damage", 4);
        double speed = c.getDouble("speed", 0.25);
        double scale = c.getDouble("scale", 1.0);
        double kb = c.getDouble("knockback-resistance", 0.0);

        Zombie z = l.getWorld().spawn(l, Zombie.class, e -> {
            e.setAdult();
            e.setShouldBurnInDay(false);
            e.setCanPickupItems(false);
            e.setRemoveWhenFarAway(false);
            e.setPersistent(true);
            e.addPotionEffect(new PotionEffect(PotionEffectType.INVISIBILITY, PotionEffect.INFINITE_DURATION, 0, false, false));
            setAttr(e, Attribute.MAX_HEALTH, realHp);
            e.setHealth(realHp);
            setAttr(e, Attribute.ATTACK_DAMAGE, dmg);
            setAttr(e, Attribute.MOVEMENT_SPEED, speed);
            setAttr(e, Attribute.SCALE, scale);
            setAttr(e, Attribute.KNOCKBACK_RESISTANCE, kb);
            setAttr(e, Attribute.FOLLOW_RANGE, 48);
            setAttr(e, Attribute.SPAWN_REINFORCEMENTS, 0);
            e.customName(comp(name));
            e.setCustomNameVisible(true);
            e.getPersistentDataContainer().set(tagKey, PersistentDataType.STRING, role);
        });
        // на случай, если сервер выдал зомби случайную экипировку
        Bukkit.getScheduler().runTask(this, () -> { if (z.isValid()) z.getEquipment().clear(); });

        ArmorStand st = spawnStand(l.clone().add(0, modelOffset(m), 0), m);
        Boss b = new Boss(z, st, m, role);
        bosses.add(b);
        return b;
    }

    /** Каждый тик: модель следует за невидимым мобом. */
    private void syncModels() {
        Iterator<Boss> it = bosses.iterator();
        while (it.hasNext()) {
            Boss b = it.next();
            if (!b.mob.isValid()) {
                if (b.stand.isValid()) b.stand.remove();
                it.remove();
                continue;
            }
            Location l = b.mob.getLocation();
            l.setY(l.getY() + modelOffset(b.model));
            l.setYaw(l.getYaw() + modelYaw(b.model));
            l.setPitch(0);
            if (b.stand.isValid()) b.stand.teleport(l);
        }
    }

    private Boss bossOf(Entity e) {
        for (Boss b : bosses) if (b.mob.equals(e)) return b;
        return null;
    }

    private int countRole(String role) {
        int n = 0;
        for (Boss b : bosses) if (b.role.equals(role) && b.mob.isValid()) n++;
        return n;
    }

    private void spawnAngry(int n) {
        if (grinch == null || !grinch.mob.isValid()) return;
        Location g = grinch.mob.getLocation();
        double r = getConfig().getDouble("angry.spawn-radius", 7);
        for (int i = 0; i < n; i++) {
            double ang = Math.random() * 2 * Math.PI;
            Location l = g.clone().add(Math.cos(ang) * r, 0, Math.sin(ang) * r);
            spawnBoss(l, Model.ANGRY, "angry", "angry");
            g.getWorld().spawnParticle(Particle.ANGRY_VILLAGER, l.clone().add(0, 1, 0), 8, 0.4, 0.6, 0.4, 0);
        }
        g.getWorld().playSound(g, Sound.ENTITY_RAVAGER_ROAR, 2f, 0.7f);
    }

    private void startAngry() {
        if (angryPhase || state != State.OPEN) return;
        angryPhase = true;
        lastWaveMs = System.currentTimeMillis();
        broadcastLines("messages.phase2");
        spawnAngry(getConfig().getInt("angry.count", 6));
        updateHpBar();
    }

    private void doAbility() {
        if (grinch == null || !grinch.mob.isValid()) return;
        Location g = grinch.mob.getLocation();
        World w = g.getWorld();
        abilityCounter++;
        if (abilityCounter % 2 == 1) {
            double r = getConfig().getDouble("grinch.stink-radius", 8);
            w.spawnParticle(Particle.HAPPY_VILLAGER, g.clone().add(0, 1, 0), 60, r / 2, 1, r / 2, 0.02);
            w.playSound(g, Sound.ENTITY_SLIME_SQUISH, 2f, 0.5f);
            for (Player p : w.getPlayers()) {
                if (p.getLocation().distance(g) <= r) {
                    p.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, 100, 1));
                    p.addPotionEffect(new PotionEffect(PotionEffectType.NAUSEA, 140, 0));
                    p.sendActionBar(net.kyori.adventure.text.Component.text(color("&a&lГринч воняет!")));
                }
            }
        } else {
            double r = getConfig().getDouble("grinch.slam-radius", 5);
            double dmg = getConfig().getDouble("grinch.slam-damage", 7);
            w.spawnParticle(Particle.EXPLOSION, g.clone().add(0, 0.3, 0), 6, r / 2, 0.1, r / 2, 0);
            w.spawnParticle(Particle.SNOWFLAKE, g.clone().add(0, 0.5, 0), 80, r / 2, 0.3, r / 2, 0.05);
            w.playSound(g, Sound.ENTITY_GENERIC_EXPLODE, 1.5f, 0.8f);
            for (Player p : w.getPlayers()) {
                if (p.getLocation().distance(g) <= r) {
                    p.damage(dmg, grinch.mob);
                    Vector v = p.getLocation().toVector().subtract(g.toVector()).setY(0);
                    if (v.lengthSquared() > 0.0001) {
                        p.setVelocity(v.normalize().multiply(1.1).setY(0.6));
                    }
                }
            }
        }
    }

    // ===================================================================== урон / смерть

    private Player playerOf(Entity d) {
        if (d instanceof Player) return (Player) d;
        if (d instanceof Projectile) {
            Object s = ((Projectile) d).getShooter();
            if (s instanceof Player) return (Player) s;
        }
        return null;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent e) {
        Boss b = bossOf(e.getEntity());
        if (b == null) return;
        Player p = null;
        if (e instanceof EntityDamageByEntityEvent) p = playerOf(((EntityDamageByEntityEvent) e).getDamager());

        if (b.role.equals("grinch")) {
            if (state != State.OPEN || p == null || grinchDying) {
                e.setCancelled(true);
                return;
            }
            double d = e.getFinalDamage();
            e.setDamage(0.0);
            grinchHp = Math.max(0, grinchHp - d);
            damage.merge(p.getUniqueId(), d, Double::sum);
            names.put(p.getUniqueId(), p.getName());
            AttributeInstance mh = b.mob.getAttribute(Attribute.MAX_HEALTH);
            double realMax = mh == null ? 100 : mh.getValue();
            double hp = Math.max(1.0, Math.min(realMax, realMax * (grinchHp / grinchMax)));
            b.mob.setHealth(hp);
            double thr = getConfig().getDouble("grinch.phase2-threshold", 0.5);
            if (!angryPhase && grinchHp <= grinchMax * thr && grinchHp > 0) {
                Bukkit.getScheduler().runTask(this, this::startAngry);
            }
            if (grinchHp <= 0) Bukkit.getScheduler().runTask(this, this::killGrinch);
        } else if (p != null) {
            String sec = b.role.equals("angry") ? "angry" : "snowmen";
            double w = getConfig().getDouble(sec + ".damage-weight", 0.25);
            damage.merge(p.getUniqueId(), e.getFinalDamage() * w, Double::sum);
            names.put(p.getUniqueId(), p.getName());
        }
    }

    @EventHandler
    public void onCombust(EntityCombustEvent e) {
        if (bossOf(e.getEntity()) != null) e.setCancelled(true);
    }

    private void killGrinch() {
        if (state != State.OPEN || grinchDying || grinch == null) return;
        grinchDying = true;
        if (grinch.mob.isValid()) grinch.mob.setHealth(0);
        else onGrinchKilled();
    }

    @EventHandler
    public void onDeath(EntityDeathEvent e) {
        Boss b = bossOf(e.getEntity());
        if (b == null) return;
        e.getDrops().clear();
        e.setDroppedExp(0);
        if (b.role.equals("grinch") && state == State.OPEN) onGrinchKilled();
    }

    private void onGrinchKilled() {
        if (state != State.OPEN) return;
        state = State.ENDING;
        endingLeft = getConfig().getInt("after-kill.teleport-seconds", 60);
        grinchHp = 0;
        for (Boss b : new ArrayList<>(bosses)) {
            if (!b.role.equals("grinch") && b.mob.isValid()) b.mob.remove();
        }
        if (hpBar != null) { hpBar.removeAll(); hpBar = null; }
        if (tpBar != null) tpBar.removeAll();
        tpBar = Bukkit.createBossBar("", BarColor.WHITE, BarStyle.SOLID);
        updateTpBar();

        broadcastLines("messages.killed");
        List<Map.Entry<UUID, Double>> top = damage.entrySet().stream()
                .sorted(Map.Entry.<UUID, Double>comparingByValue().reversed())
                .limit(3).collect(Collectors.toList());
        if (top.isEmpty()) broadcast(msg("messages.no-damage"));
        String cur = getConfig().getString("currency-name", "");
        int place = 0;
        for (Map.Entry<UUID, Double> en : top) {
            place++;
            ConfigurationSection rc = getConfig().getConfigurationSection("rewards." + place);
            if (rc == null) continue;
            String pname = names.getOrDefault(en.getKey(), "?");
            int amount = rc.getInt("amount", 0);
            broadcast(rep(msg("messages.top-line"), "%place%", String.valueOf(place), "%player%", pname,
                    "%damage%", String.valueOf(Math.round(en.getValue())), "%amount%", String.valueOf(amount), "%currency%", cur));
            for (String cmd : rc.getStringList("commands")) {
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(),
                        rep(cmd, "%player%", pname, "%amount%", String.valueOf(amount), "%place%", String.valueOf(place)));
            }
            Player op = Bukkit.getPlayer(en.getKey());
            if (rc.getBoolean("item", false)) {
                if (op != null) giveRewardItem(op); else data.set("pending-item." + en.getKey(), true);
            }
            if (op != null) {
                op.sendMessage(rep(msg("messages.reward-personal"), "%amount%", String.valueOf(amount),
                        "%place%", String.valueOf(place), "%currency%", cur));
            }
        }
        saveData();
        broadcastLines("messages.teleport-soon", "{time}", fmtLong(endingLeft));
        fireworks();
    }

    private void giveRewardItem(Player p) {
        ConfigurationSection c = getConfig().getConfigurationSection("reward-item");
        Material m = Material.matchMaterial(c == null ? "NETHER_STAR" : c.getString("material", "NETHER_STAR"));
        ItemStack it = new ItemStack(m == null ? Material.NETHER_STAR : m);
        ItemMeta meta = it.getItemMeta();
        if (c != null) {
            meta.displayName(comp(color(c.getString("name", ""))));
            meta.lore(c.getStringList("lore").stream().map(x -> comp(color(x))).collect(Collectors.toList()));
        }
        it.setItemMeta(meta);
        p.getInventory().addItem(it).values().forEach(left -> p.getWorld().dropItemNaturally(p.getLocation(), left));
        p.sendMessage(msg("messages.reward-item"));
    }

    private void fireworks() {
        Location c = center();
        if (c == null) return;
        Color[] cols = {Color.RED, Color.GREEN, Color.YELLOW, Color.WHITE, Color.AQUA};
        for (int i = 0; i < 8; i++) {
            double ang = 2 * Math.PI * i / 8;
            Location l = c.clone().add(Math.cos(ang) * 4, 1, Math.sin(ang) * 4);
            final Color col = cols[i % cols.length];
            c.getWorld().spawn(l, Firework.class, fw -> {
                FireworkMeta m = fw.getFireworkMeta();
                m.addEffect(FireworkEffect.builder().with(FireworkEffect.Type.BALL_LARGE).withColor(col).withFade(Color.WHITE).trail(true).build());
                m.setPower(1);
                fw.setFireworkMeta(m);
            });
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        String path = "pending-item." + p.getUniqueId();
        if (data.getBoolean(path, false)) {
            data.set(path, null);
            saveData();
            Bukkit.getScheduler().runTaskLater(this, () -> giveRewardItem(p), 40L);
        }
    }

    // ===================================================================== боссбары

    private void updateHpBar() {
        if (hpBar == null) return;
        double ratio = grinchMax <= 0 ? 0 : Math.max(0, Math.min(1, grinchHp / grinchMax));
        hpBar.setProgress(ratio);
        hpBar.setColor(angryPhase ? BarColor.RED : BarColor.GREEN);
        String t = getConfig().getString(angryPhase ? "bossbar.grinch-angry" : "bossbar.grinch", "");
        hpBar.setTitle(color(rep(t, "%hp%", String.valueOf((long) Math.ceil(grinchHp)), "%max%", String.valueOf((long) grinchMax))));
    }

    private void updateTpBar() {
        if (tpBar == null) return;
        int total = Math.max(1, getConfig().getInt("after-kill.teleport-seconds", 60));
        tpBar.setProgress(Math.max(0, Math.min(1, endingLeft / (double) total)));
        tpBar.setTitle(color(rep(getConfig().getString("bossbar.teleport", ""), "%time%", fmt(endingLeft))));
    }

    private void syncBar(BossBar bar) {
        if (bar == null) return;
        Location c = center();
        if (c == null) return;
        double r = getConfig().getDouble("bossbar-radius", 120);
        Set<Player> want = new HashSet<>();
        for (Player p : c.getWorld().getPlayers()) {
            if (p.getLocation().distance(c) <= r) want.add(p);
        }
        for (Player p : new ArrayList<>(bar.getPlayers())) if (!want.contains(p)) bar.removePlayer(p);
        for (Player p : want) if (!bar.getPlayers().contains(p)) bar.addPlayer(p);
    }

    // ===================================================================== голограмма

    private Location holoBase() {
        Location l = loadLoc("hologram");
        if (l != null) return l;
        Location c = center();
        return c == null ? null : c.clone().add(0, 7, 0);
    }

    private boolean holoEnabled() {
        return data.getBoolean("hologram-enabled", getConfig().getBoolean("hologram.enabled", true));
    }

    private void removeHolo() {
        for (ArmorStand a : holo) if (a.isValid()) a.remove();
        holo.clear();
    }

    private void updateHolo() {
        Location base = holoBase();
        if (!holoEnabled() || base == null) { removeHolo(); return; }
        String key = state == State.OPEN ? "open" : state == State.ENDING ? "ending" : "closed";
        long t = state == State.ENDING ? endingLeft : secondsToOpen();
        List<String> lines = new ArrayList<>();
        for (String s : getConfig().getStringList("hologram." + key)) {
            lines.add(color(rep(s, "{time}", state == State.ENDING ? fmt(t) : fmtLong(t),
                    "{hp}", String.valueOf((long) Math.ceil(grinchHp)), "{max}", String.valueOf((long) grinchMax))));
        }
        boolean ok = holo.size() == lines.size();
        for (ArmorStand a : holo) if (!a.isValid()) ok = false;
        if (!ok) {
            removeHolo();
            if (!base.getWorld().isChunkLoaded(base.getBlockX() >> 4, base.getBlockZ() >> 4)) return;
            double sp = getConfig().getDouble("hologram.line-spacing", 0.3);
            for (int i = 0; i < lines.size(); i++) {
                Location l = base.clone().add(0, (lines.size() - 1 - i) * sp, 0);
                holo.add(base.getWorld().spawn(l, ArmorStand.class, a -> {
                    a.setInvisible(true);
                    a.setGravity(false);
                    a.setMarker(true);
                    a.setSmall(true);
                    a.setPersistent(false);
                    a.setCustomNameVisible(true);
                    a.getPersistentDataContainer().set(tagKey, PersistentDataType.STRING, "holo");
                }));
            }
        }
        for (int i = 0; i < lines.size() && i < holo.size(); i++) holo.get(i).customName(comp(lines.get(i)));
    }

    // ===================================================================== локации / data

    private void saveLoc(String path, Location l) {
        data.set(path + ".world", l.getWorld().getName());
        data.set(path + ".x", l.getX());
        data.set(path + ".y", l.getY());
        data.set(path + ".z", l.getZ());
        data.set(path + ".yaw", l.getYaw());
        data.set(path + ".pitch", l.getPitch());
        saveData();
    }

    private Location loadLoc(String path) {
        ConfigurationSection s = data.getConfigurationSection(path);
        if (s == null) return null;
        World w = Bukkit.getWorld(s.getString("world", ""));
        if (w == null) return null;
        return new Location(w, s.getDouble("x"), s.getDouble("y"), s.getDouble("z"),
                (float) s.getDouble("yaw"), (float) s.getDouble("pitch"));
    }

    private String activeName() {
        return data.getString("active-location", null);
    }

    private Location center() {
        String n = activeName();
        return n == null ? null : loadLoc("locations." + n);
    }

    private Location entry() {
        String n = activeName();
        if (n == null) return null;
        Location e = loadLoc("locations." + n + ".entry");
        return e != null ? e : center();
    }

    private Set<String> locationNames() {
        ConfigurationSection s = data.getConfigurationSection("locations");
        return s == null ? new TreeSet<>() : new TreeSet<>(s.getKeys(false));
    }

    // ===================================================================== команды

    private String msg(String path) {
        return color(getConfig().getString(path, path));
    }

    private void broadcast(String s) {
        Bukkit.broadcast(comp(s));
    }

    private void broadcastLines(String path, String... rep) {
        for (String s : getConfig().getStringList(path)) Bukkit.broadcast(comp(color(rep(s, rep))));
    }

    private Player player(CommandSender s) {
        if (s instanceof Player) return (Player) s;
        s.sendMessage("§cЭту команду можно выполнить только из игры.");
        return null;
    }

    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        String sub = a.length == 0 ? "help" : a[0].toLowerCase();
        switch (sub) {
            case "help": case "?": help(s); return true;
            case "status": case "info": status(s); return true;
            case "top": top(s); return true;
            case "join": join(s); return true;
            default: break;
        }
        if (!s.hasPermission("sundtree.admin")) {
            s.sendMessage(msg("messages.no-perm"));
            return true;
        }
        switch (sub) {
            case "open": case "start":
                if (state != State.CLOSED) { s.sendMessage("§cУже идёт. /sundtree close"); return true; }
                open();
                return true;
            case "close": case "stop":
                closeEnd();
                s.sendMessage("§aЗахват закрыт.");
                return true;
            case "reload":
                reloadConfig();
                loadData();
                s.sendMessage("§aКонфиг перезагружен.");
                return true;

            // ---- голограмма
            case "sethologram": case "setholo": {
                Player p = player(s); if (p == null) return true;
                saveLoc("hologram", p.getLocation());
                removeHolo(); updateHolo();
                s.sendMessage("§aГолограмма поставлена здесь.");
                return true;
            }
            case "movehologram": case "moveholo": case "holomove": {
                // /sundtree movehologram            - перенести к себе
                // /sundtree movehologram <x> <y> <z> - на координаты
                // /sundtree movehologram ~ ~2 ~     - относительно текущей позиции голограммы
                Location cur = holoBase();
                if (a.length >= 4) {
                    if (cur == null) { s.sendMessage(msg("messages.no-location")); return true; }
                    try {
                        double x = coord(a[1], cur.getX()), y = coord(a[2], cur.getY()), z = coord(a[3], cur.getZ());
                        Location n = cur.clone(); n.setX(x); n.setY(y); n.setZ(z);
                        saveLoc("hologram", n);
                    } catch (NumberFormatException ex) { s.sendMessage("§cНеверные координаты."); return true; }
                } else {
                    Player p = player(s); if (p == null) return true;
                    saveLoc("hologram", p.getLocation());
                }
                removeHolo(); updateHolo();
                s.sendMessage("§aГолограмма перенесена.");
                return true;
            }
            case "tphologram": case "tpholo": {
                Player p = player(s); if (p == null) return true;
                Location l = holoBase();
                if (l == null) { s.sendMessage("§cГолограмма не задана."); return true; }
                p.teleport(l);
                return true;
            }
            case "hologram": case "holo": {
                if (a.length < 2) { s.sendMessage("§e/sundtree hologram <on|off|reset>"); return true; }
                switch (a[1].toLowerCase()) {
                    case "on": data.set("hologram-enabled", true); break;
                    case "off": data.set("hologram-enabled", false); break;
                    case "reset": data.set("hologram", null); break;
                    default: s.sendMessage("§e/sundtree hologram <on|off|reset>"); return true;
                }
                saveData(); removeHolo(); updateHolo();
                s.sendMessage("§aГотово.");
                return true;
            }

            // ---- спавн
            case "setspawn": {
                Player p = player(s); if (p == null) return true;
                saveLoc("spawn", p.getLocation());
                s.sendMessage("§aТочка телепорта после ивента задана.");
                return true;
            }
            case "tpspawn": {
                Player p = player(s); if (p == null) return true;
                toSpawn(p);
                return true;
            }

            // ---- локации
            case "location": case "loc": case "locations":
                return locCmd(s, a);
            case "select": case "setlocation": {
                return locCmd(s, a.length > 1 ? new String[]{"loc", "select", a[1]} : new String[]{"loc", "list"});
            }

            // ---- расписание / здоровье
            case "setday": {
                if (a.length < 2) { s.sendMessage("§e/sundtree setday <MONDAY..SUNDAY>"); return true; }
                try { DayOfWeek.valueOf(a[1].toUpperCase()); } catch (Exception ex) { s.sendMessage("§cДень: MONDAY..SUNDAY"); return true; }
                data.set("schedule.day", a[1].toUpperCase());
                saveData();
                s.sendMessage("§aДень запуска: §f" + a[1].toUpperCase() + " §7(следующий старт через " + fmtLong(secondsToOpen()) + ")");
                return true;
            }
            case "settime": {
                if (a.length < 2) { s.sendMessage("§e/sundtree settime <ЧЧ:ММ>"); return true; }
                try { LocalTime.parse(a[1].length() == 4 ? "0" + a[1] : a[1]); } catch (Exception ex) { s.sendMessage("§cФормат: 17:00"); return true; }
                data.set("schedule.time", a[1].length() == 4 ? "0" + a[1] : a[1]);
                saveData();
                s.sendMessage("§aВремя запуска: §f" + a[1] + " §7(следующий старт через " + fmtLong(secondsToOpen()) + ")");
                return true;
            }
            case "setmaxhp": {
                if (a.length < 2) { s.sendMessage("§e/sundtree setmaxhp <число>"); return true; }
                try {
                    double v = Double.parseDouble(a[1]);
                    if (v < 1) throw new NumberFormatException();
                    data.set("grinch-health", v); saveData();
                    if (state == State.OPEN) { grinchHp = Math.min(grinchHp, v); grinchMax = v; }
                    s.sendMessage("§aМаксимальное HP Гринча: §f" + (long) v);
                } catch (NumberFormatException ex) { s.sendMessage("§cНужно число."); }
                return true;
            }
            case "sethp": {
                if (state != State.OPEN) { s.sendMessage("§cЗахват не идёт."); return true; }
                if (a.length < 2) { s.sendMessage("§e/sundtree sethp <число>"); return true; }
                try {
                    grinchHp = Math.max(1, Math.min(grinchMax, Double.parseDouble(a[1])));
                    if (!angryPhase && grinchHp <= grinchMax * getConfig().getDouble("grinch.phase2-threshold", 0.5)) startAngry();
                    updateHpBar();
                    s.sendMessage("§aHP Гринча: §f" + (long) grinchHp);
                } catch (NumberFormatException ex) { s.sendMessage("§cНужно число."); }
                return true;
            }

            // ---- боссы
            case "boss": return bossCmd(s, a);

            // ---- настройка моделей
            case "modely": {
                if (a.length < 3) { s.sendMessage("§e/sundtree modely <grinch|snowman|angry|tree> <смещение>  §7(сейчас: смещение Y подвеса модели)"); return true; }
                Model m = Model.byName(a[1]);
                if (m == null) { s.sendMessage("§cМодель: grinch, snowman, angry, tree"); return true; }
                try { data.set("model-offset." + m.key, Double.parseDouble(a[2])); } catch (NumberFormatException ex) { s.sendMessage("§cНужно число."); return true; }
                saveData(); respawnTree();
                s.sendMessage("§aСмещение " + m.key + " = " + a[2] + " §7(по умолчанию " + String.format(Locale.US, "%.3f", m.defaultOffset()) + ")");
                return true;
            }
            case "modelyaw": {
                if (a.length < 3) { s.sendMessage("§e/sundtree modelyaw <модель> <градусы>  §7(если модель смотрит спиной - 180)"); return true; }
                Model m = Model.byName(a[1]);
                if (m == null) { s.sendMessage("§cМодель: grinch, snowman, angry, tree"); return true; }
                try { data.set("model-yaw." + m.key, Double.parseDouble(a[2])); } catch (NumberFormatException ex) { s.sendMessage("§cНужно число."); return true; }
                saveData();
                s.sendMessage("§aПоворот " + m.key + " = " + a[2]);
                return true;
            }
            case "testmodel": {
                Player p = player(s); if (p == null) return true;
                Model m = a.length > 1 ? Model.byName(a[1]) : Model.GRINCH;
                if (m == null) { s.sendMessage("§cМодель: grinch, snowman, angry, tree"); return true; }
                Location l = p.getLocation().add(p.getLocation().getDirection().setY(0).normalize().multiply(4));
                ArmorStand st = spawnStand(l.clone().add(0, modelOffset(m), 0), m);
                st.setRotation(p.getLocation().getYaw() + 180 + modelYaw(m), 0);
                Bukkit.getScheduler().runTaskLater(this, st::remove, 20L * 60);
                s.sendMessage("§aМодель " + m.key + " стоит перед тобой 60 сек. Подгони: /sundtree modely " + m.key + " <число>");
                return true;
            }
            case "givereward": {
                if (a.length < 2) { s.sendMessage("§e/sundtree givereward <игрок>"); return true; }
                Player t = Bukkit.getPlayer(a[1]);
                if (t == null) { s.sendMessage("§cИгрок не найден."); return true; }
                giveRewardItem(t);
                return true;
            }
            default:
                help(s);
                return true;
        }
    }

    private double coord(String s, double cur) {
        if (s.startsWith("~")) return cur + (s.length() == 1 ? 0 : Double.parseDouble(s.substring(1)));
        return Double.parseDouble(s);
    }

    private void respawnTree() {
        if (state == State.CLOSED) return;
        Location c = center();
        if (c == null) return;
        if (treeStand != null && treeStand.isValid()) treeStand.remove();
        treeStand = spawnStand(c.clone().add(0, modelOffset(Model.TREE), 0), Model.TREE);
    }

    private boolean locCmd(CommandSender s, String[] a) {
        String act = a.length < 2 ? "list" : a[1].toLowerCase();
        switch (act) {
            case "list": {
                s.sendMessage("§6Локации: §f" + (locationNames().isEmpty() ? "нет" : String.join(", ", locationNames())));
                s.sendMessage("§6Выбрана: §f" + (activeName() == null ? "—" : activeName()));
                return true;
            }
            case "add": case "set": case "create": {
                Player p = player(s); if (p == null) return true;
                if (a.length < 3) { s.sendMessage("§e/sundtree location add <имя>  §7(центр ёлки = твоя позиция)"); return true; }
                String n = a[2].toLowerCase();
                saveLoc("locations." + n, p.getLocation());
                if (activeName() == null) { data.set("active-location", n); saveData(); }
                s.sendMessage("§aЛокация §f" + n + " §aсохранена. Ёлка будет стоять здесь, Гринч появится в 8 блоках к югу.");
                return true;
            }
            case "setentry": {
                Player p = player(s); if (p == null) return true;
                String n = a.length >= 3 ? a[2].toLowerCase() : activeName();
                if (n == null || !locationNames().contains(n)) { s.sendMessage("§cЛокация не найдена."); return true; }
                saveLoc("locations." + n + ".entry", p.getLocation());
                s.sendMessage("§aТочка входа для §f" + n + " §aзадана (куда телепортирует /sundtree join).");
                return true;
            }
            case "del": case "remove": case "delete": {
                if (a.length < 3) { s.sendMessage("§e/sundtree location del <имя>"); return true; }
                String n = a[2].toLowerCase();
                if (!locationNames().contains(n)) { s.sendMessage("§cТакой локации нет."); return true; }
                if (state != State.CLOSED && n.equals(activeName())) { s.sendMessage("§cЭта локация сейчас используется."); return true; }
                data.set("locations." + n, null);
                if (n.equals(activeName())) data.set("active-location", null);
                saveData();
                s.sendMessage("§aЛокация удалена.");
                return true;
            }
            case "select": case "use": {
                if (a.length < 3) { s.sendMessage("§e/sundtree location select <имя>  §7Доступно: " + String.join(", ", locationNames())); return true; }
                String n = a[2].toLowerCase();
                if (!locationNames().contains(n)) { s.sendMessage("§cТакой локации нет."); return true; }
                if (state != State.CLOSED) { s.sendMessage("§cСначала закрой захват: /sundtree close"); return true; }
                data.set("active-location", n);
                saveData();
                removeHolo(); updateHolo();
                s.sendMessage("§aВыбрана локация §f" + n + "§a.");
                return true;
            }
            case "tp": {
                Player p = player(s); if (p == null) return true;
                String n = a.length >= 3 ? a[2].toLowerCase() : activeName();
                Location l = n == null ? null : loadLoc("locations." + n);
                if (l == null) { s.sendMessage("§cЛокация не найдена."); return true; }
                p.teleport(l);
                return true;
            }
            case "info": {
                Location c = center();
                s.sendMessage("§6Активная: §f" + (activeName() == null ? "—" : activeName()));
                if (c != null) s.sendMessage(String.format(Locale.US, "§7Мир §f%s §7x=§f%.1f §7y=§f%.1f §7z=§f%.1f", c.getWorld().getName(), c.getX(), c.getY(), c.getZ()));
                return true;
            }
            default:
                s.sendMessage("§e/sundtree location <list|add|del|select|tp|setentry|info> [имя]");
                return true;
        }
    }

    private boolean bossCmd(CommandSender s, String[] a) {
        String act = a.length < 2 ? "" : a[1].toLowerCase();
        switch (act) {
            case "spawn": {
                Player p = player(s); if (p == null) return true;
                String t = a.length > 2 ? a[2].toLowerCase() : "";
                if (t.equals("snowman") || t.equals("helper")) spawnBoss(p.getLocation(), Model.SNOWMAN, "helper", "snowmen");
                else if (t.equals("angry")) spawnBoss(p.getLocation(), Model.ANGRY, "angry", "angry");
                else { s.sendMessage("§e/sundtree boss spawn <snowman|angry>  §7(Гринч появляется только через /sundtree open)"); return true; }
                s.sendMessage("§aЗаспавнен.");
                return true;
            }
            case "killall": {
                int n = 0;
                for (Boss b : new ArrayList<>(bosses)) if (!b.role.equals("grinch") && b.mob.isValid()) { b.mob.remove(); n++; }
                s.sendMessage("§aУбрано снеговиков: " + n);
                return true;
            }
            case "kill": {
                if (state != State.OPEN) { s.sendMessage("§cЗахват не идёт."); return true; }
                grinchHp = 0; killGrinch();
                return true;
            }
            case "heal": {
                if (state != State.OPEN) { s.sendMessage("§cЗахват не идёт."); return true; }
                grinchHp = grinchMax;
                if (grinch != null && grinch.mob.isValid()) grinch.mob.setHealth(Math.min(100, grinch.mob.getAttribute(Attribute.MAX_HEALTH).getValue()));
                updateHpBar();
                s.sendMessage("§aГринч вылечен.");
                return true;
            }
            case "angry": {
                if (state != State.OPEN) { s.sendMessage("§cЗахват не идёт."); return true; }
                startAngry();
                return true;
            }
            case "wave": {
                if (state != State.OPEN) { s.sendMessage("§cЗахват не идёт."); return true; }
                spawnAngry(a.length > 2 ? parseInt(a[2], 3) : getConfig().getInt("angry.wave-count", 3));
                return true;
            }
            case "tp": {
                Player p = player(s); if (p == null) return true;
                if (grinch == null || !grinch.mob.isValid()) { s.sendMessage("§cГринча нет."); return true; }
                grinch.mob.teleport(p.getLocation());
                s.sendMessage("§aГринч телепортирован к тебе.");
                return true;
            }
            case "tphere": {
                Player p = player(s); if (p == null) return true;
                if (grinch == null || !grinch.mob.isValid()) { s.sendMessage("§cГринча нет."); return true; }
                p.teleport(grinch.mob.getLocation());
                return true;
            }
            default:
                s.sendMessage("§e/sundtree boss <spawn|killall|kill|heal|angry|wave|tp|tphere>");
                return true;
        }
    }

    private int parseInt(String s, int def) {
        try { return Integer.parseInt(s); } catch (NumberFormatException e) { return def; }
    }

    private void join(CommandSender s) {
        Player p = player(s); if (p == null) return;
        if (!p.hasPermission("sundtree.join")) { p.sendMessage(msg("messages.no-perm")); return; }
        if (state == State.CLOSED) { p.sendMessage(rep(msg("messages.join-closed"), "{time}", fmtLong(secondsToOpen()))); return; }
        if (state == State.ENDING) { p.sendMessage(msg("messages.join-ending")); return; }
        Location e = entry();
        if (e == null) { p.sendMessage(msg("messages.no-location")); return; }
        p.teleport(e);
    }

    private void top(CommandSender s) {
        if (damage.isEmpty()) { s.sendMessage(msg("messages.no-damage")); return; }
        int i = 0;
        for (Map.Entry<UUID, Double> en : damage.entrySet().stream()
                .sorted(Map.Entry.<UUID, Double>comparingByValue().reversed()).limit(10).collect(Collectors.toList())) {
            i++;
            s.sendMessage(color("&e#" + i + " &f" + names.getOrDefault(en.getKey(), "?") + " &7— &c" + Math.round(en.getValue()) + " урона"));
        }
    }

    private void status(CommandSender s) {
        s.sendMessage("§6§lSundTree §7— захват ёлки");
        s.sendMessage("§7Состояние: §f" + (state == State.CLOSED ? "закрыт" : state == State.OPEN ? "идёт бой" : "завершается"));
        if (state == State.CLOSED) s.sendMessage("§7До начала: §f" + fmtLong(secondsToOpen()));
        if (state == State.OPEN) s.sendMessage("§7Гринч: §c" + (long) Math.ceil(grinchHp) + "§7/§f" + (long) grinchMax
                + (angryPhase ? " §4(ярость)" : "") + " §7| помощники: §f" + countRole("helper") + " §7| злые: §f" + countRole("angry"));
        if (state == State.ENDING) s.sendMessage("§7Телепорт через: §f" + fmt(endingLeft));
        s.sendMessage("§7Локация: §f" + (activeName() == null ? "не выбрана" : activeName()));
    }

    private void help(CommandSender s) {
        s.sendMessage("§6§lSundTree §7— команды (/sundtree, /xmas, /tree)");
        s.sendMessage("§e/sundtree join §7— зайти на захват");
        s.sendMessage("§e/sundtree status|top §7— состояние / топ урона");
        if (!s.hasPermission("sundtree.admin")) return;
        s.sendMessage("§c— админ —");
        s.sendMessage("§e/sundtree open|close §7— запустить / закончить вручную");
        s.sendMessage("§e/sundtree location <list|add|del|select|tp|setentry|info> [имя]");
        s.sendMessage("§e/sundtree select <имя> §7— выбрать локацию");
        s.sendMessage("§e/sundtree sethologram §7— голограмма сюда  §e/sundtree movehologram [x y z | ~ ~2 ~]");
        s.sendMessage("§e/sundtree tphologram | hologram <on|off|reset>");
        s.sendMessage("§e/sundtree setspawn | tpspawn §7— точка телепорта после ивента");
        s.sendMessage("§e/sundtree setday <ДЕНЬ> | settime <ЧЧ:ММ> §7— расписание");
        s.sendMessage("§e/sundtree setmaxhp <n> | sethp <n> §7— HP Гринча");
        s.sendMessage("§e/sundtree boss <spawn|killall|kill|heal|angry|wave|tp|tphere>");
        s.sendMessage("§e/sundtree testmodel <модель> | modely <модель> <n> | modelyaw <модель> <°>");
        s.sendMessage("§e/sundtree givereward <игрок> | reload");
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command cmd, String label, String[] a) {
        List<String> out = new ArrayList<>();
        boolean admin = s.hasPermission("sundtree.admin");
        if (a.length == 1) {
            out.addAll(Arrays.asList("join", "status", "top", "help"));
            if (admin) out.addAll(Arrays.asList("open", "close", "reload", "location", "select", "sethologram", "movehologram",
                    "tphologram", "hologram", "setspawn", "tpspawn", "setday", "settime", "setmaxhp", "sethp", "boss",
                    "modely", "modelyaw", "testmodel", "givereward"));
        } else if (admin) {
            String sub = a[0].toLowerCase();
            if (a.length == 2) {
                switch (sub) {
                    case "location": case "loc": out.addAll(Arrays.asList("list", "add", "del", "select", "tp", "setentry", "info")); break;
                    case "select": out.addAll(locationNames()); break;
                    case "boss": out.addAll(Arrays.asList("spawn", "killall", "kill", "heal", "angry", "wave", "tp", "tphere")); break;
                    case "hologram": out.addAll(Arrays.asList("on", "off", "reset")); break;
                    case "setday": for (DayOfWeek d : DayOfWeek.values()) out.add(d.name()); break;
                    case "modely": case "modelyaw": case "testmodel": out.addAll(Arrays.asList("grinch", "snowman", "angry", "tree")); break;
                    case "givereward": Bukkit.getOnlinePlayers().forEach(p -> out.add(p.getName())); break;
                    default: break;
                }
            } else if (a.length == 3) {
                if (sub.equals("location") || sub.equals("loc")) {
                    String act = a[1].toLowerCase();
                    if (act.equals("del") || act.equals("select") || act.equals("tp") || act.equals("setentry")) out.addAll(locationNames());
                } else if (sub.equals("boss") && a[1].equalsIgnoreCase("spawn")) {
                    out.addAll(Arrays.asList("snowman", "angry"));
                }
            }
        }
        String last = a[a.length - 1].toLowerCase();
        return out.stream().filter(x -> x.toLowerCase().startsWith(last)).collect(Collectors.toList());
    }

    // ===================================================================== утилиты

    private static String rep(String s, String... kv) {
        for (int i = 0; i + 1 < kv.length; i += 2) s = s.replace(kv[i], kv[i + 1]);
        return s;
    }

    private static String fmt(long sec) {
        if (sec < 0) sec = 0;
        return String.format("%02d:%02d", sec / 60, sec % 60);
    }

    private static String fmtLong(long sec) {
        if (sec < 0) sec = 0;
        long d = sec / 86400, h = sec % 86400 / 3600, m = sec % 3600 / 60, c = sec % 60;
        StringBuilder b = new StringBuilder();
        if (d > 0) b.append(d).append("д ");
        if (d > 0 || h > 0) b.append(h).append("ч ");
        b.append(m).append("м ");
        if (d == 0) b.append(c).append("с");
        return b.toString().trim();
    }

    static net.kyori.adventure.text.Component comp(String legacy) {
        return net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer.legacySection().deserialize(legacy == null ? "" : legacy);
    }

    static String color(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '&' && i + 8 <= s.length() && s.charAt(i + 1) == '#' && isHex(s, i + 2, i + 8)) {
                b.append("§x");
                for (int k = i + 2; k < i + 8; k++) b.append('§').append(s.charAt(k));
                i += 7;
            } else if (ch == '&' && i + 1 < s.length() && "0123456789abcdefklmnorABCDEFKLMNOR".indexOf(s.charAt(i + 1)) >= 0) {
                b.append('§');
            } else {
                b.append(ch);
            }
        }
        return b.toString();
    }

    private static boolean isHex(String s, int from, int to) {
        for (int i = from; i < to; i++) if (Character.digit(s.charAt(i), 16) < 0) return false;
        return true;
    }
}
