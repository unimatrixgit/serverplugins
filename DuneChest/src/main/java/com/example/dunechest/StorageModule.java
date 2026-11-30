package com.example.dunechest;

import java.lang.reflect.Method;
import java.util.*;
import java.util.function.Predicate;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.block.data.Directional;
import org.bukkit.block.data.type.Barrel;
import org.bukkit.command.*;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Transformation;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

/**
 * Custom storage blocks for DuneChest, per planet and without client mods: colour-coded Ender Chests (a tagged barrel, vanilla
 * chests untouched), faster Speed Hoppers with item filters, and Auto Crafters. Vanilla barrels, hoppers and crafting tables
 * behave normally; only blocks placed from the custom items are tracked.
 */
public final class StorageModule implements Listener, CommandExecutor {
    private final JavaPlugin plugin; private final StorageData data; final StorageItems items;
    private final List<BukkitTask> tasks = new ArrayList<>();
    private final Map<String, List<UUID>> displays = new HashMap<>(); private final Map<String, String> signatures = new HashMap<>();
    private int counter;
    private Plugin itemGrader;
    private Method markCreatedItem;
    private final Map<UUID, RecipeSession> recipeSessions = new HashMap<>();
    private record RecipeSession(InventoryView view, Menu menu) {}

    private Menu menuOf(InventoryView view) {
        if (view.getTopInventory().getHolder() instanceof Menu menu) return menu;
        RecipeSession session = recipeSessions.get(view.getPlayer().getUniqueId());
        return session != null && session.view() == view ? session.menu() : null;
    }

    /** Menu holder: kind is tune, filter or recipe; blockKey names the tracked block. */
    private static final class Menu implements InventoryHolder {
        final String kind, blockKey;
        final StorageData.Placed recipeBlock;
        Inventory inventory;
        Menu(String kind, String blockKey) { this(kind, blockKey, null); }
        Menu(String kind, String blockKey, StorageData.Placed recipeBlock) {
            this.kind = kind;
            this.blockKey = blockKey;
            this.recipeBlock = recipeBlock;
        }
        @Override public Inventory getInventory() { return inventory; }
    }

    public StorageModule(JavaPlugin plugin) { this.plugin = plugin; this.data = new StorageData(plugin); this.items = new StorageItems(plugin); }

    public void start() {
        itemGrader = Bukkit.getPluginManager().getPlugin("JarvisTranslator");
        if (itemGrader != null && itemGrader.isEnabled()) {
            try {
                markCreatedItem = itemGrader.getClass().getMethod("markCreatedItem", ItemStack.class);
            } catch (NoSuchMethodException unavailable) {
                plugin.getLogger().warning("JARVIS item grading API is unavailable.");
            }
        }
        data.load(); items.registerRecipes();
        Bukkit.getPluginManager().registerEvents(this, plugin);
        tasks.add(Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 40L, 2L));
    }
    public void stop() { tasks.forEach(BukkitTask::cancel); displays.values().forEach(l -> l.forEach(this::kill)); displays.clear(); data.save(); }

    /** For the JARVIS Exchange: build a custom item by id (ender_chest, speed_hopper with tier, auto_crafter). */
    public ItemStack issue(String id, int tier) {
        ItemStack item = items.create(id, tier);
        gradeCreated(item);
        return item;
    }

    private void gradeCreated(ItemStack item) {
        if (markCreatedItem == null || !itemGrader.isEnabled()) return;
        try {
            markCreatedItem.invoke(itemGrader, item);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("JARVIS could not grade the DuneChest output", failure);
        }
    }

    // ---------- helpers ----------
    private static boolean isDye(Material m) { return m.name().endsWith("_DYE") && dyeIndex(m) >= 0; }
    private static int dyeIndex(Material m) { try { return DyeColor.valueOf(m.name().substring(0, m.name().length() - 4)).ordinal(); } catch (IllegalArgumentException e) { return -1; } }
    private static Material wool(int c) { return Material.valueOf(DyeColor.values()[StorageRules.wrap(c)].name() + "_WOOL"); }
    private static Material dye(int c) { return Material.valueOf(DyeColor.values()[StorageRules.wrap(c)].name() + "_DYE"); }
    private static Component text(String s, NamedTextColor c) { return Component.text(s, c).decoration(TextDecoration.ITALIC, false); }
    private void say(Player p, String s) { p.sendMessage(Component.text(s, NamedTextColor.GRAY)); }

    private Location locate(String key, StorageData.Placed p) {
        if (p.loc != null) return p.loc;
        String[] a = key.split(";"); World w = Bukkit.getWorld(a[0]); if (w == null) return null;
        return p.loc = new Location(w, Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3]));
    }
    private BlockFace front(Block b) { return b.getBlockData() instanceof Directional facing ? facing.getFacing() : BlockFace.SOUTH; }
    private String freq(StorageData.Placed p) { return StorageRules.frequency(p.colors, p.priv ? p.owner : null); }
    private boolean canUse(Player pl, StorageData.Placed p) { return !p.priv || p.owner == null || p.owner.equals(pl.getUniqueId()) || pl.hasPermission("dune.admin"); }

    // ---------- placing / breaking ----------
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void place(BlockPlaceEvent e) {
        String id = items.typeOf(e.getItemInHand()); if (id == null) return;
        var p = items.toPlaced(e.getItemInHand(), e.getPlayer().getUniqueId());
        Block b = e.getBlockPlaced();
        if (p.kind == StorageData.Kind.ENDER_CHEST && b.getBlockData() instanceof Barrel bar) {
            bar.setFacing(e.getPlayer().getFacing().getOppositeFace()); bar.setOpen(false); b.setBlockData(bar);
        }
        if (p.kind == StorageData.Kind.ENDER_CHEST && b.getBlockData() instanceof org.bukkit.block.data.type.EnderChest chest) {
            chest.setFacing(e.getPlayer().getFacing().getOppositeFace());
            b.setBlockData(chest);
        }
        data.blocks.put(StorageData.key(b), p); data.dirty = true;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void breakBlock(BlockBreakEvent e) {
        var p = data.at(e.getBlock()); if (p == null) return;
        boolean drops = e.isDropItems();
        e.setDropItems(false); String key = StorageData.key(e.getBlock());
        if (drops && e.getPlayer().getGameMode() != GameMode.CREATIVE) e.getBlock().getWorld().dropItemNaturally(e.getBlock().getLocation().add(0.5, 0.5, 0.5), items.fromPlaced(p));
        remove(key);
    }
    private void remove(String key) {
        data.blocks.remove(key); data.dirty = true; signatures.remove(key);
        var l = displays.remove(key); if (l != null) l.forEach(this::kill);
    }
    private void kill(UUID id) { Entity en = Bukkit.getEntity(id); if (en != null) en.remove(); }

    @EventHandler(ignoreCancelled = true) public void piston(BlockPistonExtendEvent e) { for (Block b : e.getBlocks()) if (data.at(b) != null) { e.setCancelled(true); return; } }
    @EventHandler(ignoreCancelled = true) public void piston(BlockPistonRetractEvent e) { for (Block b : e.getBlocks()) if (data.at(b) != null) { e.setCancelled(true); return; } }
    @EventHandler(ignoreCancelled = true) public void explode(EntityExplodeEvent e) { e.blockList().removeIf(b -> data.at(b) != null); }
    @EventHandler(ignoreCancelled = true) public void explode(BlockExplodeEvent e) { e.blockList().removeIf(b -> data.at(b) != null); }

    // ---------- interaction ----------
    /** The wrench is built on a knowledge book, which vanilla consumes on right-click. Never let any right-click use it up. */
    @EventHandler(priority = EventPriority.LOWEST) public void wrenchNotConsumed(PlayerInteractEvent e) {
        var a = e.getAction(); if (a != org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK && a != org.bukkit.event.block.Action.RIGHT_CLICK_AIR) return;
        ItemStack held = e.getItem(); if (held == null || !StorageItems.WRENCH.equals(items.typeOf(held))) return;
        e.setUseItemInHand(Event.Result.DENY);
    }

    /** Wrench: left-click a storage block to open its panel (works on Bedrock, and picks the exact block when several are adjacent). */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void wrench(PlayerInteractEvent e) {
        if (e.getAction() != org.bukkit.event.block.Action.LEFT_CLICK_BLOCK || e.getClickedBlock() == null) return;
        if (!StorageItems.WRENCH.equals(items.typeOf(e.getPlayer().getInventory().getItemInMainHand()))) return;
        var p = data.at(e.getClickedBlock()); if (p == null) return;
        e.setCancelled(true); panel(e.getPlayer(), e.getClickedBlock(), p);
    }
    @EventHandler(priority = EventPriority.LOWEST) public void wrenchNoBreak(BlockBreakEvent e) {
        if (StorageItems.WRENCH.equals(items.typeOf(e.getPlayer().getInventory().getItemInMainHand())) && data.at(e.getBlock()) != null) e.setCancelled(true);
    }
    private void panel(Player pl, Block b, StorageData.Placed p) {
        String key = StorageData.key(b);
        switch (p.kind) {
            case ENDER_CHEST -> { if (!canUse(pl, p)) say(pl, "This Ender Chest is private."); else tuneMenu(pl, key); }
            case SPEED_HOPPER -> openFilter(pl, key, p);
            case AUTO_CRAFTER -> openRecipe(pl, key, p);
            case BEACON -> beaconMenu(pl, key);
        }
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void interact(PlayerInteractEvent e) {
        if (e.getAction() != org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK || e.getHand() != EquipmentSlot.HAND || e.getClickedBlock() == null) return;
        Block b = e.getClickedBlock(); var p = data.at(b); if (p == null) return;
        Player pl = e.getPlayer(); ItemStack hand = pl.getInventory().getItemInMainHand(); boolean empty = hand.getType().isAir(), sneak = pl.isSneaking();
        String key = StorageData.key(b);
        switch (p.kind) {
            case ENDER_CHEST -> {
                if (sneak && !empty) {
                    e.setUseInteractedBlock(Event.Result.DENY);
                    return;
                }
                e.setCancelled(true);
                if (!canUse(pl, p)) { say(pl, "This Ender Chest is private."); return; }
                if (isDye(hand.getType()) && e.getBlockFace() == BlockFace.UP && e.getInteractionPoint() != null) {
                    int pad = StorageRules.padAt(front(b), e.getInteractionPoint().getX() - b.getX(), e.getInteractionPoint().getZ() - b.getZ());
                    p.colors[pad] = dyeIndex(hand.getType()); changed(key, p); say(pl, "Frequency: " + describe(p.colors)); return;
                }
                if (hand.getType() == Material.DIAMOND) {
                    p.priv = !p.priv; p.owner = p.priv ? pl.getUniqueId() : null; changed(key, p);
                    say(pl, p.priv ? "Ender Chest is now private to you." : "Ender Chest is now shared."); return;
                }
                if (sneak) { tuneMenu(pl, key); return; }
                pl.openInventory(data.inventory(freq(p)));
            }
            case SPEED_HOPPER -> { if (sneak && empty) { e.setCancelled(true); openFilter(pl, key, p); } }
            case AUTO_CRAFTER -> { if (sneak && !empty) return; e.setCancelled(true); openRecipe(pl, key, p); }
            case BEACON -> { if (sneak && !empty) return; e.setCancelled(true); beaconMenu(pl, key); }
        }
    }
    private String describe(int[] c) { return DyeColor.values()[c[0]].name() + " / " + DyeColor.values()[c[1]].name() + " / " + DyeColor.values()[c[2]].name(); }
    private void changed(String key, StorageData.Placed p) { data.dirty = true; signatures.remove(key); }

    // ---------- menus ----------
    private Inventory menu(String kind, String key, int size, String title) {
        var h = new Menu(kind, key); h.inventory = Bukkit.createInventory(h, size, Component.text(title)); return h.inventory;
    }
    private ItemStack icon(Material m, String name, String... lore) {
        ItemStack i = new ItemStack(m); ItemMeta meta = i.getItemMeta(); meta.displayName(text(name, NamedTextColor.WHITE));
        meta.lore(Arrays.stream(lore).map(s -> text(s, NamedTextColor.GRAY)).toList()); i.setItemMeta(meta); return i;
    }
    // ---------- colour menu: the shared DuneMenus screen model (Java canvas, Bedrock form, dialog fallback) ----------
    @SuppressWarnings("deprecation")
    private ItemStack legacyIcon(Material m, String name, String... lore) {
        ItemStack i = new ItemStack(m); ItemMeta meta = i.getItemMeta(); meta.setDisplayName(ChatColor.WHITE + name);
        meta.setLore(Arrays.stream(lore).map(l -> ChatColor.GRAY + l).toList()); i.setItemMeta(meta); return i;
    }
    private static String colourName(int c) { String n = DyeColor.values()[StorageRules.wrap(c)].name().toLowerCase(Locale.ROOT).replace('_', ' '); return Character.toUpperCase(n.charAt(0)) + n.substring(1); }

    private static ChatColor chat(int c) {
        return switch (DyeColor.values()[StorageRules.wrap(c)]) {
            case WHITE -> ChatColor.WHITE; case ORANGE -> ChatColor.GOLD; case MAGENTA -> ChatColor.LIGHT_PURPLE; case LIGHT_BLUE -> ChatColor.AQUA;
            case YELLOW -> ChatColor.YELLOW; case LIME -> ChatColor.GREEN; case PINK -> ChatColor.LIGHT_PURPLE; case GRAY -> ChatColor.DARK_GRAY;
            case LIGHT_GRAY -> ChatColor.GRAY; case CYAN -> ChatColor.DARK_AQUA; case PURPLE -> ChatColor.DARK_PURPLE; case BLUE -> ChatColor.BLUE;
            case BROWN -> ChatColor.GOLD; case GREEN -> ChatColor.DARK_GREEN; case RED -> ChatColor.RED; case BLACK -> ChatColor.DARK_GRAY;
        };
    }
    private String coloured(int[] c) { return chat(c[0]) + colourName(c[0]) + ChatColor.GRAY + " \u00b7 " + chat(c[1]) + colourName(c[1]) + ChatColor.GRAY + " \u00b7 " + chat(c[2]) + colourName(c[2]); }

    private void tuneMenu(Player pl, String key) {
        var p = data.blocks.get(key); if (p == null || p.kind != StorageData.Kind.ENDER_CHEST) return;
        if (!canUse(pl, p)) { say(pl, "This Ender Chest is private."); return; }
        Inventory model = Bukkit.createInventory(null, 27); Map<Integer, Runnable> actions = new HashMap<>();
        // Info line first, then the three pads, then the actions: the renderer lays tiles out in slot order.
        model.setItem(4, legacyIcon(Material.ENDER_EYE, ChatColor.LIGHT_PURPLE + "Frequency", coloured(p.colors),
                p.priv ? ChatColor.YELLOW + "Private" + ChatColor.GRAY + " \u00b7 only you can open it" : ChatColor.GREEN + "Shared" + ChatColor.GRAY + " \u00b7 every chest with these colours links"));
        int[] slots = {10, 11, 12};
        for (int i = 0; i < 3; i++) { final int pad = i;
            model.setItem(slots[i], legacyIcon(wool(p.colors[i]), ChatColor.GOLD + "Pad " + (i + 1), chat(p.colors[i]) + colourName(p.colors[i]), "Click to change"));
            actions.put(slots[i], () -> pickerMenu(pl, key, pad)); }
        model.setItem(14, legacyIcon(Material.DIAMOND, p.priv ? ChatColor.YELLOW + "Private" : ChatColor.GREEN + "Shared", p.priv ? "Click to share it" : "Click to make it private"));
        actions.put(14, () -> { var q = data.blocks.get(key); if (q == null) return; q.priv = !q.priv; q.owner = q.priv ? pl.getUniqueId() : null; changed(key, q); tuneMenu(pl, key); });
        model.setItem(15, legacyIcon(Material.BARREL, ChatColor.AQUA + "Open storage", "27 slots shared by this frequency"));
        actions.put(15, () -> { var q = data.blocks.get(key); if (q != null && canUse(pl, q)) pl.openInventory(data.inventory(freq(q))); });
        com.example.dunegui.NativeMenus.inventory(plugin, pl, "Ender Chest", model, actions);
    }

    private void pickerMenu(Player pl, String key, int pad) {
        var p = data.blocks.get(key); if (p == null || !canUse(pl, p)) return;
        Inventory model = Bukkit.createInventory(null, 27); Map<Integer, Runnable> actions = new HashMap<>();
        model.setItem(4, legacyIcon(Material.ENDER_EYE, ChatColor.LIGHT_PURPLE + "Pad " + (pad + 1), "Now " + chat(p.colors[pad]) + colourName(p.colors[pad]), "Pick a colour below"));
        for (int c = 0; c < 16; c++) { final int colour = c; int slot = 9 + c;
            boolean cur = p.colors[pad] == c;
            ItemStack icon = legacyIcon(dye(c), chat(c) + colourName(c) + (cur ? ChatColor.GREEN + " (current)" : ""), cur ? "Already set" : "Set pad " + (pad + 1) + " to this colour");
            if (cur) { ItemMeta m = icon.getItemMeta(); m.setEnchantmentGlintOverride(true); icon.setItemMeta(m); }
            model.setItem(slot, icon);
            actions.put(slot, () -> { var q = data.blocks.get(key); if (q == null) return; q.colors[pad] = colour; changed(key, q); tuneMenu(pl, key); });
        }
        model.setItem(26, legacyIcon(Material.ARROW, ChatColor.GRAY + "Back"));
        actions.put(26, () -> tuneMenu(pl, key));
        com.example.dunegui.NativeMenus.inventory(plugin, pl, "Ender Chest \u00b7 Pad " + (pad + 1), model, actions);
    }

    private void openFilter(Player pl, String key, StorageData.Placed p) {
        Inventory inv = menu("filter", key, 9, StorageItems.hopperName(p.tier));
        for (int i = 0; i < 5 && i < p.filter.size(); i++) inv.setItem(i, new ItemStack(p.filter.get(i)));
        inv.setItem(6, icon(p.whitelist ? Material.LIME_DYE : Material.RED_DYE, p.whitelist ? "Whitelist" : "Blacklist", "Click to switch", "Empty filter accepts everything."));
        inv.setItem(8, icon(Material.PAPER, "Click a slot with an item to set it", "Click with an empty cursor to clear"));
        pl.openInventory(inv);
    }
    /** Vanilla crafting-table window: slot 0 is the result, slots 1-9 the 3x3 grid. */
    private static int gridSlot(int g) { return g + 1; }
    private void openRecipe(Player pl, String key, StorageData.Placed p) {
        Menu holder = new Menu("recipe", key, p);
        InventoryView view = pl.openInventory(recipePreview(holder, pl.getWorld()));
        if (view != null && view.getType() == InventoryType.WORKBENCH) {
            recipeSessions.put(pl.getUniqueId(), new RecipeSession(view, holder));
        }
    }

    private Inventory recipePreview(Menu holder, World world) {
        StorageData.Placed placed = holder.recipeBlock;
        Inventory preview = Bukkit.createInventory(holder, InventoryType.WORKBENCH, Component.text(StorageItems.REPLICATOR_NAME));
        holder.inventory = preview;
        for (int g = 0; g < placed.recipe.length; g++) {
            ItemStack item = placed.recipe[g];
            preview.setItem(gridSlot(g), item == null ? null : item.clone());
        }
        previewRecipe(preview, world);
        return preview;
    }

    private void previewRecipe(Inventory inv, World w) {
        ItemStack[] m = new ItemStack[9]; for (int g = 0; g < 9; g++) m[g] = inv.getItem(gridSlot(g));
        Recipe r = Bukkit.getCraftingRecipe(m, w); inv.setItem(0, r == null ? null : r.getResult());
    }

    @EventHandler public void click(InventoryClickEvent e) {
        var top = e.getView().getTopInventory();
        if (top.getHolder() instanceof StorageData.FreqHolder) { data.dirty = true; return; }
        Menu m = menuOf(e.getView());
        if (m == null) return;
        int rawSlot = e.getRawSlot();
        if (rawSlot >= top.getSize()
                && e.getClickedInventory() != null
                && StorageRules.canUseRecipeCursor(e.getClick(), e.getAction())) {
            return;
        }
        e.setCancelled(true);
        var p = data.blocks.get(m.blockKey); if (p == null || !(e.getWhoClicked() instanceof Player pl)) return;
        if (rawSlot < 0 || rawSlot >= top.getSize()) return;
        int slot = e.getRawSlot(); ItemStack cursor = e.getCursor();
        switch (m.kind) {
            case "filter" -> {
                if (slot >= 0 && slot < 5) { top.setItem(slot, cursor == null || cursor.getType().isAir() ? null : new ItemStack(cursor.getType())); }
                if (slot == 6) { p.whitelist = !p.whitelist; top.setItem(6, icon(p.whitelist ? Material.LIME_DYE : Material.RED_DYE, p.whitelist ? "Whitelist" : "Blacklist", "Click to switch", "Empty filter accepts everything.")); data.dirty = true; }
            }
            case "recipe" -> {
                if (p != m.recipeBlock) return;
                for (int g = 0; g < 9; g++) if (slot == gridSlot(g)) { top.setItem(slot, cursor == null || cursor.getType().isAir() ? null : cursor.asOne()); previewRecipe(top, pl.getWorld()); }
            }
            default -> { }
        }
    }
    @EventHandler public void drag(InventoryDragEvent e) {
        if (menuOf(e.getView()) == null) return;
        int size = e.getView().getTopInventory().getSize();
        if (e.getRawSlots().stream().anyMatch(slot -> slot < size)) e.setCancelled(true);
    }
    @EventHandler public void close(InventoryCloseEvent e) {
        var inv = e.getInventory();
        if (inv.getHolder() instanceof StorageData.FreqHolder) { data.dirty = true; signatures.clear(); return; }
        Menu m = menuOf(e.getView());
        if (m == null) return;
        recipeSessions.computeIfPresent(e.getPlayer().getUniqueId(),
                (id, session) -> session.view() == e.getView() ? null : session);
        var p = data.blocks.get(m.blockKey);
        if (m.recipeBlock != null) {
            saveRecipeAndClearPreview(inv, m.recipeBlock == p ? p : null);
            return;
        }
        if (p == null) return;
        if (m.kind.equals("filter")) {
            p.filter = new ArrayList<>(); for (int i = 0; i < 5; i++) { var s = inv.getItem(i); if (s != null && !s.getType().isAir() && !p.filter.contains(s.getType())) p.filter.add(s.getType()); }
            data.dirty = true;
        }
    }

    private void saveRecipeAndClearPreview(Inventory preview, StorageData.Placed target) {
        try {
            if (target == null) return;
            for (int g = 0; g < target.recipe.length; g++) {
                ItemStack item = preview.getItem(gridSlot(g));
                target.recipe[g] = item == null || item.isEmpty() ? null : item.asOne();
            }
            data.dirty = true;
        } finally {
            // Nothing in the recipe window is a real player item.
            preview.clear();
        }
    }

    // ---------- vanilla hopper interplay ----------
    @EventHandler(ignoreCancelled = true) public void move(InventoryMoveItemEvent e) {
        var init = data.at(e.getInitiator().getLocation()); if (init != null && init.kind == StorageData.Kind.SPEED_HOPPER) { e.setCancelled(true); return; }
        var src = data.at(e.getSource().getLocation()); var dst = data.at(e.getDestination().getLocation());
        if (src != null && src.kind != StorageData.Kind.SPEED_HOPPER) e.setCancelled(true);
        if (dst != null && (dst.kind != StorageData.Kind.SPEED_HOPPER || !StorageRules.accepts(dst.whitelist, dst.filter, e.getItem().getType()))) e.setCancelled(true);
    }
    @EventHandler(ignoreCancelled = true) public void pickup(InventoryPickupItemEvent e) {
        var p = data.at(e.getInventory().getLocation()); if (p != null && p.kind == StorageData.Kind.SPEED_HOPPER) e.setCancelled(true);
    }

    // ---------- engine ----------
    private void tick() {
        counter++;
        for (var en : new ArrayList<>(data.blocks.entrySet())) {
            var p = en.getValue(); Location loc = locate(en.getKey(), p); if (loc == null || !loc.getWorld().isChunkLoaded(loc.getBlockX() >> 4, loc.getBlockZ() >> 4)) continue;
            Block b = loc.getBlock();
            switch (p.kind) {
                case SPEED_HOPPER -> { if (b.getType() != Material.HOPPER) { remove(en.getKey()); continue; } hopper(b, p); if (counter % 25 == 0) hopperDisplay(en.getKey(), b, p); }
                case AUTO_CRAFTER -> { if (b.getType() != Material.CRAFTING_TABLE) { remove(en.getKey()); continue; } if (counter % 10 == 0) crafter(b, p); }
                case BEACON -> { if (b.getType() != Material.SEA_LANTERN) { remove(en.getKey()); continue; }
                    if (counter % 40 == 0) beaconPulse(b, p); if (counter % 25 == 0) beaconDisplay(en.getKey(), b); }
                case ENDER_CHEST -> { if (b.getType() != Material.BARREL && b.getType() != Material.ENDER_CHEST) { remove(en.getKey()); continue; } if (counter % 25 == 0) displays(en.getKey(), b, p); }
            }
        }
        if (counter % 300 == 0 && data.dirty) data.save();
    }

    private Inventory containerAt(Block b) {
        var p = data.at(b);
        if (p != null && p.kind == StorageData.Kind.ENDER_CHEST) return data.inventory(freq(p));
        if (p != null && p.kind == StorageData.Kind.AUTO_CRAFTER) return null;
        return b.getState(false) instanceof Container c ? c.getInventory() : null;
    }

    private void hopper(Block b, StorageData.Placed p) {
        p.cooldown -= 2; if (p.cooldown > 0) return;
        if (!(b.getBlockData() instanceof org.bukkit.block.data.type.Hopper hd) || !hd.isEnabled()) return;
        if (!(b.getState(false) instanceof org.bukkit.block.Hopper hs)) return;
        var tier = StorageRules.Tier.of(p.tier); Inventory own = hs.getInventory(); boolean moved = false;
        Block out = b.getRelative(hd.getFacing()); Inventory target = containerAt(out);
        if (target != null && StorageRules.transferable(target.getType().name()) && move(own, target, tier.amount, s -> true, hd.getFacing() == BlockFace.DOWN, false) > 0) moved = true;
        Block above = b.getRelative(BlockFace.UP); Inventory source = containerAt(above);
        Predicate<ItemStack> ok = s -> StorageRules.accepts(p.whitelist, p.filter, s.getType());
        if (source != null && StorageRules.transferable(source.getType().name())) { if (move(source, own, tier.amount, ok, true, true) > 0) moved = true; }
        else if (source == null && suck(b, own, tier.amount, ok) > 0) moved = true;
        if (moved && (data.at(out) != null || data.at(above) != null)) data.dirty = true;
        p.cooldown = tier.interval;
    }

    /** The vanilla pickup area covers the hopper bowl and the block above. */
    private int suck(Block hopper, Inventory own, int max, Predicate<ItemStack> ok) {
        int moved = 0;
        BoundingBox area = new BoundingBox(hopper.getX(), hopper.getY() + 11.0 / 16, hopper.getZ(),
                hopper.getX() + 1, hopper.getY() + 2, hopper.getZ() + 1);
        for (Entity en : hopper.getWorld().getNearbyEntities(area, entity -> entity instanceof Item item && item.isValid())) {
            Item item = (Item) en; ItemStack s = item.getItemStack(); if (!ok.test(s)) continue;
            int take = Math.min(max - moved, s.getAmount()); ItemStack part = s.clone(); part.setAmount(take);
            var left = own.addItem(part); int done = take - (left.isEmpty() ? 0 : left.values().iterator().next().getAmount());
            if (done > 0) { s.setAmount(s.getAmount() - done); if (s.getAmount() <= 0) item.remove(); else item.setItemStack(s); moved += done; }
            if (moved >= max) break;
        }
        return moved;
    }

    /** Moves up to max items; returns how many moved. Furnaces are handled slot-correctly. */
    private int move(Inventory src, Inventory dst, int max, Predicate<ItemStack> ok, boolean down, boolean pulling) {
        int moved = 0;
        for (int i = 0; i < src.getSize() && moved < max; i++) {
            ItemStack s = src.getItem(i); if (s == null || s.getType().isAir() || !ok.test(s)) continue;
            if (src instanceof FurnaceInventory && i != 2) continue;
            int take = Math.min(max - moved, s.getAmount()); ItemStack part = s.clone(); part.setAmount(take);
            int left = insert(dst, part, down);
            int done = take - left; if (done <= 0) continue;
            s.setAmount(s.getAmount() - done); src.setItem(i, s.getAmount() <= 0 ? null : s); moved += done;
        }
        return moved;
    }

    private int insert(Inventory dst, ItemStack part, boolean down) {
        if (dst instanceof FurnaceInventory f) {
            int slot = down ? 0 : 1; ItemStack cur = f.getItem(slot);
            if (cur == null || cur.getType().isAir()) { f.setItem(slot, part); return 0; }
            if (!cur.isSimilar(part)) return part.getAmount();
            int room = cur.getMaxStackSize() - cur.getAmount(), add = Math.min(room, part.getAmount()); cur.setAmount(cur.getAmount() + add); f.setItem(slot, cur); return part.getAmount() - add;
        }
        var left = dst.addItem(part); return left.isEmpty() ? 0 : left.values().iterator().next().getAmount();
    }

    private void crafter(Block b, StorageData.Placed p) {
        boolean any = false; for (ItemStack s : p.recipe) if (s != null) { any = true; break; } if (!any) return;
        Inventory src = containerAt(b.getRelative(BlockFace.UP)), dst = containerAt(b.getRelative(BlockFace.DOWN));
        if (src == null || dst == null || !StorageRules.transferable(src.getType().name()) || !StorageRules.transferable(dst.getType().name())) return;
        Recipe r = Bukkit.getCraftingRecipe(p.recipe.clone(), b.getWorld()); if (r == null) return;
        ItemStack[] ingredients = src.getStorageContents();
        ItemStack[] actualGrid = new ItemStack[p.recipe.length];
        int[] consumption = StorageRules.matchIngredients(p.recipe, ingredients, actualGrid, items::matchesCraftingIngredient);
        if (consumption == null) return;
        Recipe actual = Bukkit.getCraftingRecipe(actualGrid, b.getWorld());
        if (!(r instanceof Keyed expected) || !(actual instanceof Keyed matched)
                || !expected.getKey().equals(matched.getKey())) return;
        ItemStack result = actual.getResult().clone();
        gradeCreated(result);
        Inventory probe = Bukkit.createInventory(null, Math.min(54, Math.max(9, (dst.getSize() + 8) / 9 * 9)));
        for (int i = 0; i < dst.getSize() && i < probe.getSize(); i++) probe.setItem(i, dst.getItem(i));
        if (!probe.addItem(result.clone()).isEmpty()) return;
        for (int slot = 0; slot < consumption.length; slot++) {
            if (consumption[slot] == 0) continue;
            ItemStack stack = ingredients[slot];
            int remaining = stack.getAmount() - consumption[slot];
            src.setItem(slot, remaining == 0 ? null : stack.asQuantity(remaining));
        }
        dst.addItem(result); data.dirty = true;
    }


    // ---------- Dune Beacon: vanilla beacon rules without the beam or the sky requirement ----------
    private static final Set<Material> PAYMENT = Set.of(Material.IRON_INGOT, Material.GOLD_INGOT, Material.EMERALD, Material.DIAMOND, Material.NETHERITE_INGOT);
    private static PotionEffectType effect(String name) {
        return switch (name) { case "SPEED" -> PotionEffectType.SPEED; case "HASTE" -> PotionEffectType.HASTE; case "RESISTANCE" -> PotionEffectType.RESISTANCE;
            case "JUMP_BOOST" -> PotionEffectType.JUMP_BOOST; case "STRENGTH" -> PotionEffectType.STRENGTH; case "REGENERATION" -> PotionEffectType.REGENERATION; default -> null; };
    }
    private static String pretty(String name) { String n = name.toLowerCase(Locale.ROOT).replace('_', ' '); return Character.toUpperCase(n.charAt(0)) + n.substring(1); }
    private static Material effectIcon(String name) {
        return switch (name) { case "SPEED" -> Material.SUGAR; case "HASTE" -> Material.GOLDEN_PICKAXE; case "RESISTANCE" -> Material.IRON_CHESTPLATE;
            case "JUMP_BOOST" -> Material.RABBIT_FOOT; case "STRENGTH" -> Material.BLAZE_POWDER; default -> Material.GOLDEN_APPLE; };
    }
    /** Pyramid level 0-4 from the layers of beacon base blocks below, exactly like vanilla. */
    private int beaconLevel(Block b) {
        int level = 0;
        for (int layer = 1; layer <= 4; layer++) {
            int y = b.getY() - layer; if (y < b.getWorld().getMinHeight()) break;
            boolean full = true;
            for (int x = -layer; x <= layer && full; x++) for (int z = -layer; z <= layer; z++)
                if (!b.getWorld().isChunkLoaded((b.getX() + x) >> 4, (b.getZ() + z) >> 4)
                        || !Tag.BEACON_BASE_BLOCKS.isTagged(b.getWorld().getBlockAt(b.getX() + x, y, b.getZ() + z).getType())) { full = false; break; }
            if (!full) break; level = layer;
        }
        return level;
    }
    private void beaconPulse(Block b, StorageData.Placed p) {
        if (p.primary == null) return;
        int level = beaconLevel(b); if (!BeaconRules.validChoice(level, p.primary, p.secondary)) return;
        int range = BeaconRules.range(level), dur = BeaconRules.durationTicks(level);
        var primary = effect(p.primary); if (primary == null) return;
        int amp = BeaconRules.primaryAmplifier(level, p.primary, p.secondary); boolean regen = BeaconRules.regeneration(level, p.primary, p.secondary);
        BoundingBox area = new BoundingBox(b.getX() - range, b.getY() - range, b.getZ() - range,
                b.getX() + 1 + range, b.getY() + 1 + range + b.getWorld().getMaxHeight() - b.getWorld().getMinHeight(),
                b.getZ() + 1 + range);
        for (Player pl : b.getWorld().getPlayers()) {
            if (pl.getGameMode() == GameMode.SPECTATOR || !area.overlaps(pl.getBoundingBox())) continue;
            pl.addPotionEffect(new PotionEffect(primary, dur, amp, true, true, true));
            if (regen) pl.addPotionEffect(new PotionEffect(PotionEffectType.REGENERATION, dur, 0, true, true, true));
        }
    }
    private void beaconDisplay(String key, Block b) {
        String sig = "beacon"; var ids = displays.get(key);
        if (sig.equals(signatures.get(key)) && ids != null && ids.stream().allMatch(id -> { Entity en = Bukkit.getEntity(id); return en != null && en.isValid(); })) return;
        if (ids != null) ids.forEach(this::kill);
        var body = b.getWorld().spawn(b.getLocation().add(0.5, 0.5, 0.5), ItemDisplay.class, id -> {
            id.setItemStack(items.create(StorageItems.BEACON, 1)); id.setPersistent(false); id.setBrightness(new Display.Brightness(15, 15)); id.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.NONE);
            id.setTransformation(new Transformation(new Vector3f(), new AxisAngle4f(), new Vector3f(1.002f, 1.002f, 1.002f), new AxisAngle4f()));
        });
        displays.put(key, new ArrayList<>(List.of(body.getUniqueId()))); signatures.put(key, sig);
    }
    private String payText() { return "Costs 1 iron ingot, gold ingot, emerald, diamond or netherite ingot"; }

    private void beaconMenu(Player pl, String key) {
        var p = data.blocks.get(key); if (p == null || p.kind != StorageData.Kind.BEACON) return;
        Block b = currentBeacon(pl, key, p);
        if (b == null) return;
        int level = beaconLevel(b);
        Inventory model = Bukkit.createInventory(null, 27); Map<Integer, Runnable> actions = new HashMap<>();
        String now = p.primary == null ? "No effect set" : pretty(p.primary) + (p.secondary == null ? "" : " + " + (p.secondary.equals(p.primary) ? "power II" : pretty(p.secondary)));
        model.setItem(4, legacyIcon(Material.SEA_LANTERN, StorageItems.POWERCORE_NAME, level == 0 ? "No pyramid below - build iron, gold, emerald, diamond or netherite blocks" : "Level " + level + " - range " + BeaconRules.range(level) + " blocks", now));
        var options = BeaconRules.primaries(level); int slot = 10;
        for (String name : options) { final String choice = name; int sl = slot++;
            model.setItem(sl, legacyIcon(effectIcon(name), pretty(name), level >= 4 ? "Choose, then pick a secondary" : "Click to set", level >= 4 ? "" : payText()));
            actions.put(sl, () -> { if (level >= 4) beaconSecondary(pl, key, p, choice); else beaconConfirm(pl, key, p, choice, null); });
        }
        com.example.dunegui.NativeMenus.inventory(plugin, pl, StorageItems.POWERCORE_NAME, model, actions);
    }
    private void beaconSecondary(Player pl, String key, StorageData.Placed expected, String primary) {
        Block block = currentBeacon(pl, key, expected);
        if (block == null) return;
        int level = beaconLevel(block);
        if (level < 4) { beaconMenu(pl, key); return; }
        Inventory model = Bukkit.createInventory(null, 27); Map<Integer, Runnable> actions = new HashMap<>();
        model.setItem(4, legacyIcon(effectIcon(primary), pretty(primary), "Pick the secondary effect", payText()));
        int slot = 10;
        for (String sec : BeaconRules.secondaries(level, primary)) { final String choice = sec; int sl = slot++;
            model.setItem(sl, legacyIcon(effectIcon(sec), sec.equals(primary) ? pretty(primary) + " II" : pretty(sec), "Click to set"));
            actions.put(sl, () -> beaconConfirm(pl, key, expected, primary, choice)); }
        model.setItem(slot, legacyIcon(Material.BARRIER, "No secondary", "Primary only"));
        actions.put(slot, () -> beaconConfirm(pl, key, expected, primary, null));
        com.example.dunegui.NativeMenus.inventory(plugin, pl, StorageItems.POWERCORE_NAME, model, actions);
    }
    private static boolean beaconPayment(ItemStack item) {
        if (item == null || item.isEmpty() || !PAYMENT.contains(item.getType())) return false;
        ItemMeta meta = item.getItemMeta();
        return !meta.hasDisplayName() && !meta.hasItemName() && !meta.hasItemModel()
                && !meta.hasCustomModelData() && !meta.hasEnchants()
                && BeaconRules.ordinaryPaymentMetadata(meta.getPersistentDataContainer().getKeys().stream()
                        .map(NamespacedKey::toString).collect(java.util.stream.Collectors.toSet()));
    }

    private Block currentBeacon(Player player, String key, StorageData.Placed expected) {
        if (data.blocks.get(key) != expected) return null;
        Location at = locate(key, expected);
        if (at == null || !at.getWorld().equals(player.getWorld()) || player.getLocation().distanceSquared(at) > 64
                || !at.getWorld().isChunkLoaded(at.getBlockX() >> 4, at.getBlockZ() >> 4)) return null;
        Block block = at.getBlock();
        return block.getType() == Material.SEA_LANTERN ? block : null;
    }

    private void beaconConfirm(Player pl, String key, StorageData.Placed p, String primary, String secondary) {
        Block block = currentBeacon(pl, key, p);
        if (block == null) { say(pl, "This beacon is no longer in reach."); return; }
        int level = beaconLevel(block);
        if (!BeaconRules.validChoice(level, primary, secondary)) { say(pl, "That effect is not available at this beacon's level."); return; }
        if (pl.getGameMode() != GameMode.CREATIVE) {
            Inventory inventory = pl.getInventory();
            ItemStack[] slots = inventory.getStorageContents();
            int paymentSlot = 0;
            while (paymentSlot < slots.length) {
                ItemStack item = slots[paymentSlot];
                if (beaconPayment(item)) break;
                paymentSlot++;
            }
            if (paymentSlot == slots.length) { say(pl, payText() + "."); return; }
            ItemStack payment = slots[paymentSlot];
            inventory.setItem(paymentSlot, payment.getAmount() == 1 ? null : payment.asQuantity(payment.getAmount() - 1));
        }
        p.primary = primary; p.secondary = secondary; data.dirty = true;
        say(pl, StorageItems.POWERCORE_NAME + " set: " + pretty(primary) + (secondary == null ? "" : " + " + (secondary.equals(primary) ? "power II" : pretty(secondary))) + ".");
        beaconPulse(block, p);
    }

    // ---------- display entities (pads on top, most common item on the front) ----------
    /** Custom-model overlay (scaled 1.01) over the vanilla hopper so Speed Hoppers look distinct; spout follows the hopper's facing. */
    private void hopperDisplay(String key, Block b, StorageData.Placed p) {
        BlockFace face = b.getBlockData() instanceof org.bukkit.block.data.type.Hopper h ? h.getFacing() : BlockFace.DOWN;
        String sig = face + "|" + p.tier;
        var ids = displays.get(key);
        if (sig.equals(signatures.get(key)) && ids != null && ids.stream().allMatch(id -> { Entity en = Bukkit.getEntity(id); return en != null && en.isValid(); })) return;
        if (ids != null) ids.forEach(this::kill);
        boolean side = face != BlockFace.DOWN;
        Location centre = b.getLocation().add(0.5, 0.5, 0.5);
        centre.setYaw(switch (face) { case WEST -> 90f; case NORTH -> 180f; case EAST -> -90f; default -> 0f; });
        var body = b.getWorld().spawn(centre, ItemDisplay.class, id -> {
            id.setItemStack(items.hopperDisplayItem(p.tier, side)); id.setPersistent(false); id.setBrightness(new Display.Brightness(15, 15)); id.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.NONE);
            id.setTransformation(new Transformation(new Vector3f(), new AxisAngle4f(), new Vector3f(1.01f, 1.01f, 1.01f), new AxisAngle4f()));
        });
        displays.put(key, new ArrayList<>(List.of(body.getUniqueId()))); signatures.put(key, sig);
    }

    private void displays(String key, Block b, StorageData.Placed p) {
        boolean barrel = b.getType() == Material.BARREL;
        BlockFace f = front(b); Material common = StorageRules.mostCommon(Arrays.asList(data.inventory(freq(p)).getContents()));
        String sig = f + "|" + StorageRules.colorsToString(p.colors) + "|" + common;
        var ids = displays.get(key);
        if (sig.equals(signatures.get(key)) && ids != null && ids.stream().allMatch(id -> { Entity en = Bukkit.getEntity(id); return en != null && en.isValid(); })) return;
        if (ids != null) ids.forEach(this::kill);
        List<UUID> made = new ArrayList<>(); World w = b.getWorld();
        Location centre = b.getLocation().add(0.5, 0.5, 0.5);
        centre.setYaw(switch (f) { case WEST -> 90f; case NORTH -> 180f; case EAST -> -90f; default -> 0f; });
        var body = w.spawn(centre, ItemDisplay.class, id -> {
            ItemStack shell = items.create(StorageItems.ENDER, 1);
            if (barrel) {
                ItemMeta meta = shell.getItemMeta();
                meta.setItemModel(new NamespacedKey("dunerealms", "ender_chest_barrel_display"));
                shell.setItemMeta(meta);
            }
            id.setItemStack(shell); id.setPersistent(false); id.setBrightness(new Display.Brightness(15, 15)); id.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.NONE);
            id.setTransformation(new Transformation(new Vector3f(), new AxisAngle4f(), new Vector3f(1.01f, 1.01f, 1.01f), new AxisAngle4f()));
        });
        made.add(body.getUniqueId());
        for (int i = 0; i < 3; i++) {
            double[] c = StorageRules.padCentre(f, i); final int idx = i;
            float width = barrel ? 0.27f : 0.20f;
            float padY = barrel ? 1.012f : 0.879f;
            var d = w.spawn(b.getLocation(), BlockDisplay.class, bd -> {
                bd.setBlock(wool(p.colors[idx]).createBlockData()); bd.setPersistent(false); bd.setBrightness(new Display.Brightness(15, 15));
                bd.setTransformation(new Transformation(new Vector3f((float) (c[0] - width / 2), padY, (float) (c[1] - width / 2)),
                        new AxisAngle4f(), new Vector3f(width, barrel ? 0.05f : 0.035f, width), new AxisAngle4f()));
            });
            made.add(d.getUniqueId());
        }
        if (common != null) {
            double depth = barrel ? 0.52 : 0.45;
            Location at = b.getLocation().add(0.5 + f.getModX() * depth, barrel ? 0.55 : 0.30, 0.5 + f.getModZ() * depth);
            at.setYaw(switch (f) { case WEST -> 90f; case NORTH -> 180f; case EAST -> -90f; default -> 0f; });
            var d = w.spawn(at, ItemDisplay.class, id -> {
                id.setItemStack(new ItemStack(common)); id.setPersistent(false); id.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.FIXED);
                id.setTransformation(new Transformation(new Vector3f(), new AxisAngle4f(), new Vector3f(barrel ? 0.45f : 0.32f), new AxisAngle4f()));
            });
            made.add(d.getUniqueId());
        }
        displays.put(key, made); signatures.put(key, sig);
    }

    /** Click-free way in for clients that cannot sneak-click: opens the settings of the storage block being looked at (within 5 blocks). */
    private void settingsAtCrosshair(Player pl) {
        Block b = pl.getTargetBlockExact(5); var p = b == null ? null : data.at(b);
        if (p == null) { say(pl, "Look at a DuneChest device within 5 blocks, or left-click it with a Wrench."); return; }
        panel(pl, b, p);
    }
    // ---------- /dunechest give ----------
    @Override public boolean onCommand(CommandSender s, Command c, String l, String[] a) {
        if (a.length >= 1 && a[0].equalsIgnoreCase("panel") && s instanceof Player pl) { settingsAtCrosshair(pl); return true; }
        if (!s.hasPermission("dune.admin")) { s.sendMessage("Look at a DuneChest device and use a Wrench or /dunechest panel."); return true; }
        if (a.length < 2 || !a[0].equalsIgnoreCase("give")) { s.sendMessage("/dunechest give <player> <ender|hopper1|hopper2|hopper3|crafter|wrench|beacon> [amount]"); return true; }
        Player t = Bukkit.getPlayerExact(a[1]); if (t == null || a.length < 3) { s.sendMessage("Player offline or missing item."); return true; }
        ItemStack item = switch (a[2].toLowerCase(Locale.ROOT)) { case "ender" -> items.create(StorageItems.ENDER, 1); case "hopper1" -> items.create(StorageItems.HOPPER, 1);
            case "hopper2" -> items.create(StorageItems.HOPPER, 2); case "hopper3" -> items.create(StorageItems.HOPPER, 3); case "crafter" -> items.create(StorageItems.CRAFTER, 1); case "wrench" -> items.create(StorageItems.WRENCH, 1); case "beacon" -> items.create(StorageItems.BEACON, 1); default -> null; };
        if (item == null) { s.sendMessage("Unknown item."); return true; }
        int n = 1; try { if (a.length > 3) n = Math.max(1, Math.min(64, Integer.parseInt(a[3]))); } catch (NumberFormatException ignored) { }
        gradeCreated(item);
        item.setAmount(n); t.getInventory().addItem(item).values().forEach(r -> t.getWorld().dropItemNaturally(t.getLocation(), r)); s.sendMessage("Gave " + n + " " + a[2] + " to " + t.getName()); return true;
    }
}
