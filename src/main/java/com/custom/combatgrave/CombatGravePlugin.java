package com.custom.combatgrave;

import com.destroystokyo.paper.profile.PlayerProfile;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.block.Block;
import org.bukkit.block.Skull;
import org.bukkit.block.TileState;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class CombatGravePlugin extends JavaPlugin implements Listener, CommandExecutor {

    private static final Pattern TIME_PATTERN = Pattern.compile("^(\\d{1,3}):([0-5]\\d)$");
    private final Map<UUID, CombatTag> combatTags = new HashMap<>();
    private final Map<Location, GraveData> activeGraves = new HashMap<>();
    private NamespacedKey graveKey;
    private int combatDurationSeconds;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        combatDurationSeconds = getConfig().getInt("combat-seconds", 15);
        graveKey = new NamespacedKey(this, "combat_grave");

        Bukkit.getPluginManager().registerEvents(this, this);
        if (getCommand("combatlogtime") != null) {
            getCommand("combatlogtime").setExecutor(this);
        }

        // Actionbar countdown task (runs every 5 ticks for smooth updates)
        Bukkit.getScheduler().runTaskTimer(this, this::tickCombatTimers, 5L, 5L);
    }

    @Override
    public void onDisable() {
        // Clean up active graves safely on shutdown if needed
        combatTags.clear();
    }

    private void tickCombatTimers() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<UUID, CombatTag>> iterator = combatTags.entrySet().iterator();

        while (iterator.hasNext()) {
            Map.Entry<UUID, CombatTag> entry = iterator.next();
            UUID uuid = entry.getKey();
            CombatTag tag = entry.getValue();
            Player player = Bukkit.getPlayer(uuid);

            if (player == null || !player.isOnline()) {
                iterator.remove();
                continue;
            }

            long remainingMillis = tag.expiresAt - now;
            if (remainingMillis <= 0) {
                iterator.remove();
                player.sendActionBar(Component.text("Combat ended", NamedTextColor.GREEN));
            } else {
                long secondsLeft = (long) Math.ceil(remainingMillis / 1000.0);
                player.sendActionBar(Component.text(
                        "You are in combat " + secondsLeft + " seconds",
                        NamedTextColor.RED
                ));
            }
        }
    }

    private void tagPlayers(Player p1, Player p2) {
        if (p1.equals(p2)) return;
        long expiresAt = System.currentTimeMillis() + (combatDurationSeconds * 1000L);
        combatTags.put(p1.getUniqueId(), new CombatTag(p2.getUniqueId(), expiresAt));
        combatTags.put(p2.getUniqueId(), new CombatTag(p1.getUniqueId(), expiresAt));

        p1.sendActionBar(Component.text("You are in combat " + combatDurationSeconds + " seconds", NamedTextColor.RED));
        p2.sendActionBar(Component.text("You are in combat " + combatDurationSeconds + " seconds", NamedTextColor.RED));
    }

    private void endCombatImmediately(UUID playerUuid) {
        if (combatTags.remove(playerUuid) != null) {
            Player player = Bukkit.getPlayer(playerUuid);
            if (player != null && player.isOnline()) {
                player.sendActionBar(Component.text("Combat ended", NamedTextColor.GREEN));
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityDamageByEntity(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Player victim)) return;

        Player attacker = null;
        if (event.getDamager() instanceof Player p) {
            attacker = p;
        } else if (event.getDamager() instanceof Projectile proj && proj.getShooter() instanceof Player p) {
            attacker = p;
        }

        if (attacker != null && !attacker.equals(victim)) {
            tagPlayers(attacker, victim);
        }
    }

    @EventHandler
    public void onPlayerDeath(PlayerDeathEvent event) {
        Player dead = event.getEntity();
        CombatTag tag = combatTags.remove(dead.getUniqueId());

        if (tag != null) {
            // End combat for the opponent immediately
            endCombatImmediately(tag.opponentUuid);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerQuit(PlayerQuitEvent event) {
        Player quitter = event.getPlayer();
        CombatTag tag = combatTags.remove(quitter.getUniqueId());

        if (tag == null || tag.expiresAt <= System.currentTimeMillis()) {
            return;
        }

        // End combat for the player they were fighting
        endCombatImmediately(tag.opponentUuid);

        // Snapshot inventory slots (0-35 main/hotbar, 36-39 armor, 40 offhand)
        PlayerInventory inv = quitter.getInventory();
        ItemStack[] exactSlots = new ItemStack[41];
        boolean hasItems = false;

        for (int i = 0; i < 41; i++) {
            ItemStack item = inv.getItem(i);
            if (item != null && !item.getType().isAir()) {
                exactSlots[i] = item.clone();
                hasItems = true;
            }
        }

        // Clear quitter's inventory so nothing duplicates or drops
        inv.clear();
        quitter.saveData();

        if (!hasItems) return;

        spawnGrave(quitter, exactSlots);
    }

    private void spawnGrave(Player victim, ItemStack[] exactSlots) {
        Location loc = victim.getLocation().getBlock().getLocation();

        // Find a safe replaceable block if standing inside something solid
        Block targetBlock = loc.getBlock();
        if (!targetBlock.isReplaceable()) {
            Block above = targetBlock.getRelative(0, 1, 0);
            if (above.isReplaceable()) {
                targetBlock = above;
                loc = targetBlock.getLocation();
            }
        }

        targetBlock.setType(Material.PLAYER_HEAD, false);

        if (targetBlock.getState() instanceof Skull skull) {
            PlayerProfile profile = Bukkit.createProfile(victim.getUniqueId(), victim.getName());
            profile.completeFromCache();
            skull.setPlayerProfile(profile);
            skull.getPersistentDataContainer().set(graveKey, PersistentDataType.BYTE, (byte) 1);
            skull.update(true, false);
        }

        GraveData graveData = new GraveData(loc, victim.getName(), exactSlots);
        activeGraves.put(loc, graveData);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onGraveInteract(PlayerInteractEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) return;
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK) return;

        Block block = event.getClickedBlock();
        if (block == null || block.getType() != Material.PLAYER_HEAD) return;

        Location loc = block.getLocation();
        GraveData grave = activeGraves.get(loc);
        if (grave == null) return;

        event.setCancelled(true);
        Player player = event.getPlayer();

        // Shift + Right-Click: Restore items into exact matching slots unless occupied
        if (player.isSneaking()) {
            PlayerInventory playerInv = player.getInventory();
            Inventory graveInv = grave.getInventory();
            boolean transferredAny = false;

            for (int slot = 0; slot < 41; slot++) {
                ItemStack graveItem = graveInv.getItem(slot);
                if (graveItem == null || graveItem.getType().isAir()) continue;

                ItemStack currentPlayerItem = playerInv.getItem(slot);
                if (currentPlayerItem == null || currentPlayerItem.getType().isAir()) {
                    playerInv.setItem(slot, graveItem.clone());
                    graveInv.setItem(slot, null);
                    transferredAny = true;
                }
            }

            if (transferredAny) {
                player.playSound(loc, Sound.ENTITY_ITEM_PICKUP, 1.0f, 1.0f);
            }

            checkAndRemoveIfEmpty(grave);
            return;
        }

        // Normal Right-Click: Open 54-slot double chest GUI with chest sound
        loc.getWorld().playSound(loc, Sound.BLOCK_CHEST_OPEN, 1.0f, 1.0f);
        player.openInventory(grave.getInventory());
    }

      @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        if (event.getInventory().getHolder() instanceof GraveData grave) {
            Bukkit.getScheduler().runTask(this, () -> checkAndRemoveIfEmpty(grave));
        }
    }

    @EventHandler
    public void onInventoryDrag(InventoryDragEvent event) {
        if (event.getInventory().getHolder() instanceof GraveData grave) {
            Bukkit.getScheduler().runTask(this, () -> checkAndRemoveIfEmpty(grave));
        }
    }

    @EventHandler
    public void onInventoryClose(InventoryCloseEvent event) {
        if (event.getInventory().getHolder() instanceof GraveData grave) {
            grave.location.getWorld().playSound(grave.location, Sound.BLOCK_CHEST_CLOSE, 1.0f, 1.0f);
            checkAndRemoveIfEmpty(grave);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onGraveBreak(BlockBreakEvent event) {
        Block block = event.getBlock();
        if (block.getType() != Material.PLAYER_HEAD) return;

        GraveData grave = activeGraves.remove(block.getLocation());
        if (grave != null) {
            event.setDropItems(false);
            for (ItemStack item : grave.getInventory().getContents()) {
                if (item != null && !item.getType().isAir()) {
                    block.getWorld().dropItemNaturally(block.getLocation().add(0.5, 0.5, 0.5), item);
                }
            }
            // Close GUI for anyone currently viewing it
            grave.getInventory().getViewers().forEach(human -> human.closeInventory());
        }
    }

    private void checkAndRemoveIfEmpty(GraveData grave) {
        if (!activeGraves.containsKey(grave.location)) return;

        for (ItemStack item : grave.getInventory().getContents()) {
            if (item != null && !item.getType().isAir()) {
                return; // Still has items
            }
        }

        // All items taken: remove grave block and clean up
        activeGraves.remove(grave.location);
        grave.getInventory().getViewers().forEach(human -> human.closeInventory());
        if (grave.location.getBlock().getType() == Material.PLAYER_HEAD) {
            grave.location.getBlock().setType(Material.AIR);
        }
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (args.length != 1) {
            sender.sendMessage(Component.text("Usage: /combatlogtime MM:SS (e.g. /combatlogtime 00:30)", NamedTextColor.RED));
            return true;
        }

        Matcher matcher = TIME_PATTERN.matcher(args[0]);
        if (!matcher.matches()) {
            sender.sendMessage(Component.text("Invalid format! Use MM:SS (e.g. 01:30 for 1 minute 30 seconds).", NamedTextColor.RED));
            return true;
        }

        int minutes = Integer.parseInt(matcher.group(1));
        int seconds = Integer.parseInt(matcher.group(2));
        int totalSeconds = (minutes * 60) + seconds;

        if (totalSeconds <= 0) {
            sender.sendMessage(Component.text("Combat time must be greater than 00:00.", NamedTextColor.RED));
            return true;
        }

        this.combatDurationSeconds = totalSeconds;
        getConfig().set("combat-seconds", totalSeconds);
        saveConfig();

        sender.sendMessage(Component.text(
                String.format("Combat log timer updated to %02d:%02d (%d seconds).", minutes, seconds, totalSeconds),
                NamedTextColor.GREEN
        ));
        return true;
    }

    private record CombatTag(UUID opponentUuid, long expiresAt) {}

    private static class GraveData implements InventoryHolder {
        private final Location location;
        private final Inventory inventory;

        public GraveData(Location location, String victimName, ItemStack[] exactSlots) {
            this.location = location;
            this.inventory = Bukkit.createInventory(this, 54, Component.text(victimName + "'s Grave"));
            for (int i = 0; i < exactSlots.length; i++) {
                if (exactSlots[i] != null) {
                    this.inventory.setItem(i, exactSlots[i]);
                }
            }
        }

        @Override
        public @NotNull Inventory getInventory() {
            return inventory;
        }
    }
}
