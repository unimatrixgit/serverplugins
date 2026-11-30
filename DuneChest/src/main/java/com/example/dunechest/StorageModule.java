package com.example.dunechest;

import java.util.*;
import java.util.function.Predicate;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.*;
import org.bukkit.block.*;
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
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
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

    /** Menu holder: kind is tune, filter or recipe; blockKey names the tracked block. */
    private static final class Menu implements InventoryHolder {
        final String kind, blockKey; Inventory inventory;
        Menu(String kind, String blockKey) { this.kind = kind; this.blockKey = blockKey; }
        @Override public Inventory getInventory() { return inventory; }
    }

    public StorageModule(JavaPlugin plugin) { this.plugin = plugin; this.data = new StorageData(plugin); this.items = new StorageItems(plugin); }

    public void start() {
        data.load(); items.registerRecipes();
        Bukkit.getPluginManager().registerEvents(this, plugin);
        tasks.add(Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 40L, 2L));
    }
    public void stop() { tasks.forEach(BukkitTask::cancel); displays.values().forEach(l -> l.forEach(this::kill)); displays.clear(); data.save(); }

    /** For the JARVIS Exchange: build a custom item by id (ender_chest, speed_hopper with tier, auto_crafter). */
    public ItemStack issue(String id, int tier) { return items.create(id, tier); }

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
    private BlockFace front(Block b) { return b.getBlockData() instanceof Barrel bar ? bar.getFacing() : BlockFace.SOUTH; }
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
        }
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true) public void interact(PlayerInteractEvent e) {
        if (e.getAction() != org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK || e.getHand() != EquipmentSlot.HAND || e.getClickedBlock() == null) return;
        Block b = e.getClickedBlock(); var p = data.at(b); if (p == null) return;
        Player pl = e.getPlayer(); ItemStack hand = pl.getInventory().getItemInMainHand(); boolean empty = hand.getType().isAir(), sneak = pl.isSneaking();
        String key = StorageData.key(b);
        switch (p.kind) {
            case ENDER_CHEST -> {
                if (sneak && !empty) return;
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

    private void tuneMenu(Player pl, String key) {
        var p = data.blocks.get(key); if (p == null || p.kind != StorageData.Kind.ENDER_CHEST) return;
        if (!canUse(pl, p)) { say(pl, "This Ender Chest is private."); return; }
        Inventory model = Bukkit.createInventory(null, 27); Map<Integer, Runnable> actions = new HashMap<>();
        int[] slots = {11, 13, 15};
        for (int i = 0; i < 3; i++) { final int pad = i;
            model.setItem(slots[i], legacyIcon(wool(p.colors[i]), "Pad " + (i + 1) + ": " + colourName(p.colors[i]), "Click to choose a colour"));
            actions.put(slots[i], () -> pickerMenu(pl, key, pad)); }
        model.setItem(4, legacyIcon(Material.ENDER_EYE, "Frequency", describe(p.colors), p.priv ? "Private" : "Shared by everyone with this frequency"));
        model.setItem(22, legacyIcon(Material.DIAMOND, p.priv ? "Private - click to share" : "Shared - click to make private", "Private chests only open for their owner"));
        actions.put(22, () -> { var q = data.blocks.get(key); if (q == null) return; q.priv = !q.priv; q.owner = q.priv ? pl.getUniqueId() : null; changed(key, q); tuneMenu(pl, key); });
        model.setItem(26, legacyIcon(Material.BARREL, "Open storage", "27 slots shared by this frequency"));
        actions.put(26, () -> { var q = data.blocks.get(key); if (q != null && canUse(pl, q)) pl.openInventory(data.inventory(freq(q))); });
        com.example.dunegui.NativeMenus.inventory(plugin, pl, "Ender Chest", model, actions);
    }

    private void pickerMenu(Player pl, String key, int pad) {
        var p = data.blocks.get(key); if (p == null || !canUse(pl, p)) return;
        Inventory model = Bukkit.createInventory(null, 27); Map<Integer, Runnable> actions = new HashMap<>();
        for (int c = 0; c < 16; c++) { final int colour = c; int slot = (c / 8) * 9 + (c % 8) + 1 + 0;
            ItemStack icon = legacyIcon(dye(c), colourName(c) + (p.colors[pad] == c ? "  (current)" : ""), "Set pad " + (pad + 1) + " to " + colourName(c).toLowerCase(Locale.ROOT));
            if (p.colors[pad] == c) { ItemMeta m = icon.getItemMeta(); m.setEnchantmentGlintOverride(true); icon.setItemMeta(m); }
            model.setItem(slot, icon);
            actions.put(slot, () -> { var q = data.blocks.get(key); if (q == null) return; q.colors[pad] = colour; changed(key, q); tuneMenu(pl, key); });
        }
        model.setItem(22, legacyIcon(Material.ARROW, "Back"));
        actions.put(22, () -> tuneMenu(pl, key));
        com.example.dunegui.NativeMenus.inventory(plugin, pl, "Ender Chest - Pad " + (pad + 1), model, actions);
    }

    private void openFilter(Player pl, String key, StorageData.Placed p) {
        Inventory inv = menu("filter", key, 9, "Hopper Filter");
        for (int i = 0; i < 5 && i < p.filter.size(); i++) inv.setItem(i, new ItemStack(p.filter.get(i)));
        inv.setItem(6, icon(p.whitelist ? Material.LIME_DYE : Material.RED_DYE, p.whitelist ? "Whitelist" : "Blacklist", "Click to switch", "Empty filter accepts everything."));
        inv.setItem(8, icon(Material.PAPER, "Click a slot with an item to set it", "Click with an empty cursor to clear"));
        pl.openInventory(inv);
    }
    private static int gridSlot(int g) { return (g / 3) * 9 + (g % 3) + 1; }
    private void openRecipe(Player pl, String key, StorageData.Placed p) {
        Inventory inv = menu("recipe", key, 27, "Auto Crafter Recipe");
        for (int g = 0; g < 9; g++) inv.setItem(gridSlot(g), p.recipe[g] == null ? null : p.recipe[g].clone());
        previewRecipe(inv, pl.getWorld()); pl.openInventory(inv);
    }
    private void previewRecipe(Inventory inv, World w) {
        ItemStack[] m = new ItemStack[9]; for (int g = 0; g < 9; g++) m[g] = inv.getItem(gridSlot(g));
        Recipe r = Bukkit.getCraftingRecipe(m, w); inv.setItem(14, r == null ? icon(Material.BARRIER, "No recipe") : r.getResult());
    }

    @EventHandler public void click(InventoryClickEvent e) {
        var top = e.getView().getTopInventory();
        if (top.getHolder() instanceof StorageData.FreqHolder) { data.dirty = true; return; }
        if (!(top.getHolder() instanceof Menu m)) return;
        e.setCancelled(true);
        var p = data.blocks.get(m.blockKey); if (p == null || !(e.getWhoClicked() instanceof Player pl)) return;
        if (e.getClickedInventory() != top) return;
        int slot = e.getRawSlot(); ItemStack cursor = e.getCursor();
        switch (m.kind) {
            case "filter" -> {
                if (slot >= 0 && slot < 5) { top.setItem(slot, cursor == null || cursor.getType().isAir() ? null : new ItemStack(cursor.getType())); }
                if (slot == 6) { p.whitelist = !p.whitelist; top.setItem(6, icon(p.whitelist ? Material.LIME_DYE : Material.RED_DYE, p.whitelist ? "Whitelist" : "Blacklist", "Click to switch", "Empty filter accepts everything.")); data.dirty = true; }
            }
            case "recipe" -> {
                for (int g = 0; g < 9; g++) if (slot == gridSlot(g)) { top.setItem(slot, cursor == null || cursor.getType().isAir() ? null : cursor.asOne()); previewRecipe(top, pl.getWorld()); }
            }
            default -> { }
        }
    }
    @EventHandler public void drag(InventoryDragEvent e) { if (e.getView().getTopInventory().getHolder() instanceof Menu) e.setCancelled(true); }
    @EventHandler public void close(InventoryCloseEvent e) {
        var inv = e.getInventory();
        if (inv.getHolder() instanceof StorageData.FreqHolder) { data.dirty = true; signatures.clear(); return; }
        if (!(inv.getHolder() instanceof Menu m)) return;
        var p = data.blocks.get(m.blockKey); if (p == null) return;
        if (m.kind.equals("filter")) {
            p.filter = new ArrayList<>(); for (int i = 0; i < 5; i++) { var s = inv.getItem(i); if (s != null && !s.getType().isAir() && !p.filter.contains(s.getType())) p.filter.add(s.getType()); }
            data.dirty = true;
        } else if (m.kind.equals("recipe")) {
            for (int g = 0; g < 9; g++) { var s = inv.getItem(gridSlot(g)); p.recipe[g] = s == null || s.getType().isAir() ? null : s.asOne(); }
            data.dirty = true;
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
                case ENDER_CHEST -> { if (b.getType() != Material.BARREL) { remove(en.getKey()); continue; } if (counter % 25 == 0) displays(en.getKey(), b, p); }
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
        else if (source == null && !above.getType().isSolid()) { if (suck(above, own, tier.amount, ok) > 0) moved = true; }
        if (moved && (data.at(out) != null || data.at(above) != null)) data.dirty = true;
        p.cooldown = tier.interval;
    }

    private int suck(Block above, Inventory own, int max, Predicate<ItemStack> ok) {
        int moved = 0;
        for (Entity en : above.getWorld().getNearbyEntities(above.getBoundingBox(), x -> x instanceof Item)) {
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
        int[] consumption = StorageRules.matchIngredients(p.recipe, ingredients, actualGrid);
        if (consumption == null) return;
        Recipe actual = Bukkit.getCraftingRecipe(actualGrid, b.getWorld());
        if (!(r instanceof Keyed expected) || !(actual instanceof Keyed matched)
                || !expected.getKey().equals(matched.getKey())) return;
        ItemStack result = actual.getResult().clone();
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
            id.setItemStack(items.hopperDisplayItem(p.tier, side)); id.setPersistent(false); id.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.NONE);
            id.setTransformation(new Transformation(new Vector3f(), new AxisAngle4f(), new Vector3f(1.01f, 1.01f, 1.01f), new AxisAngle4f()));
        });
        displays.put(key, new ArrayList<>(List.of(body.getUniqueId()))); signatures.put(key, sig);
    }

    private void displays(String key, Block b, StorageData.Placed p) {
        BlockFace f = front(b); Material common = StorageRules.mostCommon(Arrays.asList(data.inventory(freq(p)).getContents()));
        String sig = f + "|" + StorageRules.colorsToString(p.colors) + "|" + common;
        var ids = displays.get(key);
        if (sig.equals(signatures.get(key)) && ids != null && ids.stream().allMatch(id -> { Entity en = Bukkit.getEntity(id); return en != null && en.isValid(); })) return;
        if (ids != null) ids.forEach(this::kill);
        List<UUID> made = new ArrayList<>(); World w = b.getWorld();
        Location centre = b.getLocation().add(0.5, 0.5, 0.5);
        centre.setYaw(switch (f) { case WEST -> 90f; case NORTH -> 180f; case EAST -> -90f; default -> 0f; });
        var body = w.spawn(centre, ItemDisplay.class, id -> {
            id.setItemStack(items.create(StorageItems.ENDER, 1)); id.setPersistent(false); id.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.NONE);
            id.setTransformation(new Transformation(new Vector3f(), new AxisAngle4f(), new Vector3f(1.01f, 1.01f, 1.01f), new AxisAngle4f()));
        });
        made.add(body.getUniqueId());
        for (int i = 0; i < 3; i++) {
            double[] c = StorageRules.padCentre(f, i); final int idx = i;
            var d = w.spawn(b.getLocation().add(0, 1, 0), BlockDisplay.class, pad -> {
                pad.setBlock(wool(p.colors[idx]).createBlockData());
                pad.setPersistent(false);
                pad.setBrightness(new Display.Brightness(15, 15));
                pad.setTransformation(new Transformation(
                        new Vector3f((float) (c[0] - 0.145), 0.025f, (float) (c[1] - 0.145)),
                        new AxisAngle4f(), new Vector3f(0.29f, 0.055f, 0.29f), new AxisAngle4f()));
            });
            made.add(d.getUniqueId());
        }
        if (common != null) {
            Location at = b.getLocation().add(0.5 + f.getModX() * 0.52, 0.55, 0.5 + f.getModZ() * 0.52);
            at.setYaw(switch (f) { case WEST -> 90f; case NORTH -> 180f; case EAST -> -90f; default -> 0f; });
            var d = w.spawn(at, ItemDisplay.class, id -> {
                id.setItemStack(new ItemStack(common)); id.setPersistent(false); id.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.FIXED);
                id.setTransformation(new Transformation(new Vector3f(), new AxisAngle4f(), new Vector3f(0.45f, 0.45f, 0.45f), new AxisAngle4f()));
            });
            made.add(d.getUniqueId());
        }
        displays.put(key, made); signatures.put(key, sig);
    }

    /** Click-free way in for clients that cannot sneak-click: opens the settings of the storage block being looked at (within 5 blocks). */
    private void settingsAtCrosshair(Player pl) {
        Block b = pl.getTargetBlockExact(5); var p = b == null ? null : data.at(b);
        if (p == null) { say(pl, "Look at an Ender Chest or Speed Hopper (within 5 blocks), or left-click it with a Wrench."); return; }
        panel(pl, b, p);
    }
    // ---------- /dunechest give ----------
    @Override public boolean onCommand(CommandSender s, Command c, String l, String[] a) {
        if (a.length >= 1 && a[0].equalsIgnoreCase("panel") && s instanceof Player pl) { settingsAtCrosshair(pl); return true; }
        if (!s.hasPermission("dune.admin")) { s.sendMessage("Look at an Ender Chest or Speed Hopper and use a Wrench or /dunechest panel."); return true; }
        if (a.length < 2 || !a[0].equalsIgnoreCase("give")) { s.sendMessage("/dunechest give <player> <ender|hopper1|hopper2|hopper3|crafter|wrench> [amount]"); return true; }
        Player t = Bukkit.getPlayerExact(a[1]); if (t == null || a.length < 3) { s.sendMessage("Player offline or missing item."); return true; }
        ItemStack item = switch (a[2].toLowerCase(Locale.ROOT)) { case "ender" -> items.create(StorageItems.ENDER, 1); case "hopper1" -> items.create(StorageItems.HOPPER, 1);
            case "hopper2" -> items.create(StorageItems.HOPPER, 2); case "hopper3" -> items.create(StorageItems.HOPPER, 3); case "crafter" -> items.create(StorageItems.CRAFTER, 1); case "wrench" -> items.create(StorageItems.WRENCH, 1); default -> null; };
        if (item == null) { s.sendMessage("Unknown item."); return true; }
        int n = 1; try { if (a.length > 3) n = Math.max(1, Math.min(64, Integer.parseInt(a[3]))); } catch (NumberFormatException ignored) { }
        item.setAmount(n); t.getInventory().addItem(item).values().forEach(r -> t.getWorld().dropItemNaturally(t.getLocation(), r)); s.sendMessage("Gave " + n + " " + a[2] + " to " + t.getName()); return true;
    }
}
