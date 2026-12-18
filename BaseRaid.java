package dev.baseraid;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockDispenseArmorEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockIgniteEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * BaseRaid
 *  1. TNT-only base protection and raiding
 *  2. Pumpkin helmet restriction
 *  3. Player interrogation and loot transfer
 */
public final class BaseRaid extends JavaPlugin implements Listener, CommandExecutor {

    // ------------------------------------------------------------------ data

    static final class Claim {
        final UUID owner;
        final String world;
        final int cx, cz, r;
        final Set<UUID> members = new HashSet<>();

        Claim(UUID owner, String world, int cx, int cz, int r) {
            this.owner = owner; this.world = world; this.cx = cx; this.cz = cz; this.r = r;
        }

        boolean contains(Location l) {
            return l.getWorld() != null && l.getWorld().getName().equals(world)
                    && Math.abs(l.getBlockX() - cx) <= r && Math.abs(l.getBlockZ() - cz) <= r;
        }

        boolean overlaps(String w, int x, int z, int rr) {
            return world.equals(w) && Math.abs(cx - x) <= r + rr && Math.abs(cz - z) <= r + rr;
        }

        boolean isMember(UUID u) { return owner.equals(u) || members.contains(u); }
    }

    static final class Session {
        final UUID interrogator, target;
        final Inventory gui;
        int taken = 0;
        BukkitTask timeout;

        Session(UUID interrogator, UUID target, Inventory gui) {
            this.interrogator = interrogator; this.target = target; this.gui = gui;
        }
    }

    private final List<Claim> claims = new ArrayList<>();
    private final Map<UUID, Session> sessions = new HashMap<>();   // keyed by target
    private final Map<UUID, Long> cooldowns = new HashMap<>();     // keyed by interrogator

    // ------------------------------------------------------------- lifecycle

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadClaims();
        getServer().getPluginManager().registerEvents(this, this);
        getCommand("base").setExecutor(this);
        getCommand("interrogate").setExecutor(this);
        getServer().getScheduler().runTaskTimer(this, () -> {
            if (!getConfig().getBoolean("pumpkin.restricted")) return;
            for (Player p : getServer().getOnlinePlayers()) enforcePumpkin(p);
        }, 20L, 5L);
    }

    @Override
    public void onDisable() {
        for (UUID t : new ArrayList<>(sessions.keySet())) endSession(t);
        saveClaims();
    }

    private void loadClaims() {
        File f = new File(getDataFolder(), "claims.yml");
        if (!f.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(f);
        ConfigurationSection root = y.getConfigurationSection("claims");
        if (root == null) return;
        for (String k : root.getKeys(false)) {
            ConfigurationSection s = root.getConfigurationSection(k);
            if (s == null) continue;
            Claim c = new Claim(UUID.fromString(s.getString("owner")), s.getString("world"),
                    s.getInt("x"), s.getInt("z"), s.getInt("r"));
            for (String m : s.getStringList("members")) c.members.add(UUID.fromString(m));
            claims.add(c);
        }
    }

    private void saveClaims() {
        YamlConfiguration y = new YamlConfiguration();
        int i = 0;
        for (Claim c : claims) {
            String p = "claims." + (i++) + ".";
            y.set(p + "owner", c.owner.toString());
            y.set(p + "world", c.world);
            y.set(p + "x", c.cx);
            y.set(p + "z", c.cz);
            y.set(p + "r", c.r);
            y.set(p + "members", c.members.stream().map(UUID::toString).toList());
        }
        try {
            y.save(new File(getDataFolder(), "claims.yml"));
        } catch (IOException ex) {
            getLogger().warning("Could not save claims.yml: " + ex.getMessage());
        }
    }

    // --------------------------------------------------------------- helpers

    private static void msg(CommandSender s, String text, NamedTextColor color) {
        s.sendMessage(Component.text(text, color));
    }

    private Claim claimAt(Location l) {
        for (Claim c : claims) if (c.contains(l)) return c;
        return null;
    }

    private boolean canBuild(Player p, Location l) {
        Claim c = claimAt(l);
        return c == null || c.isMember(p.getUniqueId()) || p.hasPermission("baseraid.bypass");
    }

    private boolean raidable(Claim c) {
        if (!getConfig().getBoolean("raid.owner-offline-protection")) return true;
        if (Bukkit.getPlayer(c.owner) != null) return true;
        for (UUID m : c.members) if (Bukkit.getPlayer(m) != null) return true;
        return false;
    }

    // ============================================== 1. TNT-ONLY BASE PROTECTION

    @EventHandler(ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        if (!canBuild(e.getPlayer(), e.getBlock().getLocation())) {
            e.setCancelled(true);
            msg(e.getPlayer(), "This base can only be broken into with TNT.", NamedTextColor.RED);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        if (!canBuild(e.getPlayer(), e.getBlock().getLocation())) {
            e.setCancelled(true);
            msg(e.getPlayer(), "You can't build in someone else's base.", NamedTextColor.RED);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent e) {
        Player p = e.getPlayer();

        // Pumpkin: block equipping by right-clicking in the air
        if (e.getAction() == Action.RIGHT_CLICK_AIR && getConfig().getBoolean("pumpkin.restricted")
                && !p.hasPermission("baseraid.pumpkin")) {
            ItemStack it = e.getItem();
            if (it != null && it.getType() == Material.CARVED_PUMPKIN) {
                e.setCancelled(true);
                return;
            }
        }

        Block b = e.getClickedBlock();
        if (b == null) return;
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK && e.getAction() != Action.PHYSICAL) return;
        if (!canBuild(p, b.getLocation())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBucketEmpty(PlayerBucketEmptyEvent e) {
        if (!canBuild(e.getPlayer(), e.getBlock().getLocation())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBucketFill(PlayerBucketFillEvent e) {
        if (!canBuild(e.getPlayer(), e.getBlock().getLocation())) e.setCancelled(true);
    }

    /** Primed TNT is the ONLY thing that can damage claimed blocks. */
    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onEntityExplode(EntityExplodeEvent e) {
        boolean tnt = e.getEntity() instanceof TNTPrimed;
        e.blockList().removeIf(b -> {
            Claim c = claimAt(b.getLocation());
            return c != null && !(tnt && raidable(c));
        });
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onBlockExplode(BlockExplodeEvent e) {
        e.blockList().removeIf(b -> claimAt(b.getLocation()) != null);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBurn(BlockBurnEvent e) {
        if (claimAt(e.getBlock().getLocation()) != null) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onIgnite(BlockIgniteEvent e) {
        Claim c = claimAt(e.getBlock().getLocation());
        if (c == null) return;
        Player p = e.getPlayer();
        if (p != null) {
            if (!canBuild(p, e.getBlock().getLocation())) e.setCancelled(true);
            return;
        }
        // Allow TNT ignition by redstone/dispensers etc.; block spreading fire, lava, lightning, explosions
        switch (e.getCause()) {
            case SPREAD, LAVA, LIGHTNING, EXPLOSION, FIREBALL, ENDER_CRYSTAL -> e.setCancelled(true);
            default -> { }
        }
    }

    private boolean pistonCrosses(Block piston, List<Block> moved, BlockFace dir) {
        Claim home = claimAt(piston.getLocation());
        if (claimAt(piston.getRelative(dir).getLocation()) != home) return true;
        for (Block b : moved) {
            if (claimAt(b.getLocation()) != home) return true;
            if (claimAt(b.getRelative(dir).getLocation()) != home) return true;
            if (claimAt(b.getRelative(dir.getOppositeFace()).getLocation()) != home) return true;
        }
        return false;
    }

    @EventHandler(ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent e) {
        if (pistonCrosses(e.getBlock(), e.getBlocks(), e.getDirection())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent e) {
        if (pistonCrosses(e.getBlock(), e.getBlocks(), e.getDirection())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onEntityChangeBlock(EntityChangeBlockEvent e) {
        if (e.getEntity() instanceof Player || e.getEntityType() == EntityType.FALLING_BLOCK) return;
        if (claimAt(e.getBlock().getLocation()) != null) e.setCancelled(true); // wither, enderman, ravager...
    }

    @EventHandler(ignoreCancelled = true)
    public void onFlow(BlockFromToEvent e) {
        Claim to = claimAt(e.getToBlock().getLocation());
        if (to != null && to != claimAt(e.getBlock().getLocation())) e.setCancelled(true);
    }

    // ================================================ 2. PUMPKIN HELMET RESTRICTION

    private void enforcePumpkin(Player p) {
        if (p.hasPermission("baseraid.pumpkin")) return;
        ItemStack h = p.getInventory().getHelmet();
        if (h != null && h.getType() == Material.CARVED_PUMPKIN) {
            p.getInventory().setHelmet(null);
            for (ItemStack left : p.getInventory().addItem(h).values())
                p.getWorld().dropItemNaturally(p.getLocation(), left);
            msg(p, "You are not allowed to wear a pumpkin helmet.", NamedTextColor.RED);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onDispenseArmor(BlockDispenseArmorEvent e) {
        if (!getConfig().getBoolean("pumpkin.restricted")) return;
        if (e.getItem().getType() == Material.CARVED_PUMPKIN
                && e.getTargetEntity() instanceof Player p && !p.hasPermission("baseraid.pumpkin")) {
            e.setCancelled(true);
        }
    }

    // ============================================ 3. INTERROGATION & LOOT TRANSFER

    private Session sessionByGui(Inventory inv) {
        for (Session s : sessions.values()) if (s.gui.equals(inv)) return s;
        return null;
    }

    private Session sessionByInterrogator(UUID id) {
        for (Session s : sessions.values()) if (s.interrogator.equals(id)) return s;
        return null;
    }

    private void refreshGui(Session s, Player target) {
        ItemStack filler = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
        ItemMeta fm = filler.getItemMeta();
        fm.displayName(Component.text(" "));
        filler.setItemMeta(fm);
        for (int i = 0; i < 54; i++) {
            if (i <= 40) {
                ItemStack it = target.getInventory().getItem(i);
                s.gui.setItem(i, it == null ? null : it.clone());
            } else {
                s.gui.setItem(i, filler);
            }
        }
    }

    private void startInterrogation(Player cop, Player target) {
        if (cop.equals(target)) { msg(cop, "You can't interrogate yourself.", NamedTextColor.RED); return; }
        if (sessionByInterrogator(cop.getUniqueId()) != null) { msg(cop, "You are already interrogating someone.", NamedTextColor.RED); return; }
        if (sessions.containsKey(target.getUniqueId())) { msg(cop, "That player is already being interrogated.", NamedTextColor.RED); return; }
        if (!cop.getWorld().equals(target.getWorld())
                || cop.getLocation().distance(target.getLocation()) > getConfig().getDouble("interrogation.range")) {
            msg(cop, "You must be closer to your target.", NamedTextColor.RED);
            return;
        }
        long now = System.currentTimeMillis();
        long cd = getConfig().getLong("interrogation.cooldown-seconds") * 1000L;
        Long last = cooldowns.get(cop.getUniqueId());
        if (last != null && now - last < cd) {
            msg(cop, "Interrogation on cooldown for " + ((cd - (now - last)) / 1000 + 1) + "s.", NamedTextColor.RED);
            return;
        }
        cooldowns.put(cop.getUniqueId(), now);

        Inventory gui = Bukkit.createInventory(null, 54, Component.text("Interrogating " + target.getName()));
        Session s = new Session(cop.getUniqueId(), target.getUniqueId(), gui);
        refreshGui(s, target);
        target.closeInventory();
        sessions.put(target.getUniqueId(), s);

        long secs = getConfig().getLong("interrogation.duration-seconds");
        s.timeout = getServer().getScheduler().runTaskLater(this, () -> endSession(target.getUniqueId()), secs * 20L);

        target.showTitle(Title.title(Component.text("Interrogation", NamedTextColor.RED),
                Component.text(cop.getName() + " is searching you", NamedTextColor.GRAY)));
        msg(target, "You are being interrogated and cannot move.", NamedTextColor.RED);
        cop.openInventory(gui);
        msg(cop, "Click an item to take it (max " + getConfig().getInt("interrogation.max-items") + " stacks).", NamedTextColor.GOLD);
    }

    private void endSession(UUID targetId) {
        Session s = sessions.remove(targetId);
        if (s == null) return;
        if (s.timeout != null) s.timeout.cancel();
        Player cop = Bukkit.getPlayer(s.interrogator);
        Player target = Bukkit.getPlayer(s.target);
        if (cop != null) {
            if (cop.getOpenInventory().getTopInventory().equals(s.gui)) cop.closeInventory();
            msg(cop, "Interrogation ended.", NamedTextColor.GOLD);
        }
        if (target != null) msg(target, "The interrogation is over.", NamedTextColor.GREEN);
    }

    private void endSessionsFor(UUID id) {
        endSession(id);
        Session s = sessionByInterrogator(id);
        if (s != null) endSession(s.target);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onGuiClick(InventoryClickEvent e) {
        Session s = sessionByGui(e.getView().getTopInventory());
        if (s == null) return;
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player cop) || !cop.getUniqueId().equals(s.interrogator)) return;
        if (!e.getView().getTopInventory().equals(e.getClickedInventory())) return;
        int slot = e.getSlot();
        if (slot < 0 || slot > 40) return;

        Player target = Bukkit.getPlayer(s.target);
        if (target == null) { endSession(s.target); return; }

        ItemStack it = target.getInventory().getItem(slot);
        if (it == null || it.getType().isAir()) return;
        if (s.taken >= getConfig().getInt("interrogation.max-items")) {
            msg(cop, "Transfer limit reached.", NamedTextColor.RED);
            return;
        }
        int before = it.getAmount();
        Map<Integer, ItemStack> left = cop.getInventory().addItem(it.clone());
        if (left.isEmpty()) {
            target.getInventory().setItem(slot, null);
        } else {
            int remaining = left.get(0).getAmount();
            if (remaining == before) { msg(cop, "Your inventory is full.", NamedTextColor.RED); return; }
            it.setAmount(remaining);
            target.getInventory().setItem(slot, it);
        }
        s.taken++;
        refreshGui(s, target);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onGuiDrag(InventoryDragEvent e) {
        if (sessionByGui(e.getView().getTopInventory()) != null) e.setCancelled(true);
    }

    @EventHandler
    public void onGuiClose(InventoryCloseEvent e) {
        Session s = sessionByGui(e.getInventory());
        if (s != null) endSession(s.target);
    }

    @EventHandler(ignoreCancelled = true)
    public void onFrozenMove(PlayerMoveEvent e) {
        if (!sessions.containsKey(e.getPlayer().getUniqueId())) return;
        Location from = e.getFrom(), to = e.getTo();
        if (from.getX() != to.getX() || from.getY() != to.getY() || from.getZ() != to.getZ()) {
            Location l = from.clone();
            l.setYaw(to.getYaw());
            l.setPitch(to.getPitch());
            e.setTo(l);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onFrozenDrop(PlayerDropItemEvent e) {
        if (sessions.containsKey(e.getPlayer().getUniqueId())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onFrozenOpen(InventoryOpenEvent e) {
        if (sessions.containsKey(e.getPlayer().getUniqueId())) e.setCancelled(true);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) { endSessionsFor(e.getPlayer().getUniqueId()); }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) { endSessionsFor(e.getEntity().getUniqueId()); }

    // -------------------------------------------------------------- commands

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!(sender instanceof Player p)) { msg(sender, "Players only.", NamedTextColor.RED); return true; }

        if (cmd.getName().equalsIgnoreCase("interrogate")) {
            if (!p.hasPermission("baseraid.interrogate")) { msg(p, "No permission.", NamedTextColor.RED); return true; }
            if (args.length != 1) { msg(p, "Usage: /interrogate <player|release>", NamedTextColor.RED); return true; }
            if (args[0].equalsIgnoreCase("release")) {
                Session s = sessionByInterrogator(p.getUniqueId());
                if (s == null) msg(p, "You aren't interrogating anyone.", NamedTextColor.RED);
                else endSession(s.target);
                return true;
            }
            Player t = Bukkit.getPlayerExact(args[0]);
            if (t == null) { msg(p, "Player not found.", NamedTextColor.RED); return true; }
            startInterrogation(p, t);
            return true;
        }

        // /base
        if (args.length == 0) { msg(p, "Usage: /base <claim|unclaim|trust|untrust|info> [player]", NamedTextColor.RED); return true; }
        Location loc = p.getLocation();
        Claim here = claimAt(loc);

        switch (args[0].toLowerCase()) {
            case "claim" -> {
                int max = getConfig().getInt("claim.max-per-player");
                long owned = claims.stream().filter(c -> c.owner.equals(p.getUniqueId())).count();
                if (owned >= max) { msg(p, "You already have the maximum number of bases.", NamedTextColor.RED); return true; }
                int r = getConfig().getInt("claim.radius");
                String w = loc.getWorld().getName();
                for (Claim c : claims) {
                    if (c.overlaps(w, loc.getBlockX(), loc.getBlockZ(), r)) {
                        msg(p, "That would overlap another base.", NamedTextColor.RED);
                        return true;
                    }
                }
                claims.add(new Claim(p.getUniqueId(), w, loc.getBlockX(), loc.getBlockZ(), r));
                saveClaims();
                msg(p, "Base claimed. Only TNT can damage it from now on.", NamedTextColor.GREEN);
            }
            case "unclaim" -> {
                if (here == null || (!here.owner.equals(p.getUniqueId()) && !p.hasPermission("baseraid.bypass"))) {
                    msg(p, "Stand inside your own base.", NamedTextColor.RED);
                    return true;
                }
                claims.remove(here);
                saveClaims();
                msg(p, "Base removed.", NamedTextColor.GREEN);
            }
            case "trust", "untrust" -> {
                if (args.length != 2) { msg(p, "Usage: /base " + args[0] + " <player>", NamedTextColor.RED); return true; }
                if (here == null || !here.owner.equals(p.getUniqueId())) {
                    msg(p, "Stand inside your own base.", NamedTextColor.RED);
                    return true;
                }
                OfflinePlayer t = Bukkit.getOfflinePlayerIfCached(args[1]);
                if (t == null) { msg(p, "Unknown player.", NamedTextColor.RED); return true; }
                if (args[0].equalsIgnoreCase("trust")) here.members.add(t.getUniqueId());
                else here.members.remove(t.getUniqueId());
                saveClaims();
                msg(p, "Updated trusted players.", NamedTextColor.GREEN);
            }
            case "info" -> {
                if (here == null) { msg(p, "You're not in a base.", NamedTextColor.GRAY); return true; }
                OfflinePlayer o = Bukkit.getOfflinePlayer(here.owner);
                msg(p, "Owner: " + o.getName() + " | Trusted: " + here.members.size(), NamedTextColor.GOLD);
            }
            default -> msg(p, "Usage: /base <claim|unclaim|trust|untrust|info> [player]", NamedTextColor.RED);
        }
        return true;
    }
}
