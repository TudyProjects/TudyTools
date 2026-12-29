package com.tudysmp.tudytools;

import com.tudysmp.tudytools.util.UpdateChecker;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.Sound;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.Container;
import org.bukkit.block.data.Ageable;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.DecimalFormat;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class TudyToolsPlugin extends JavaPlugin implements TabExecutor, Listener {

    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final DecimalFormat FMT = new DecimalFormat("#,##0.##");
    private static final Pattern DURATION_PART = Pattern.compile("(\\d+)\\s*(gun|gün|g|d|saat|h|dk|m|sn|s)", Pattern.CASE_INSENSITIVE);

    public enum ToolType {
        PICKAXE("pickaxe", Material.NETHERITE_PICKAXE, "3x3x3 alan kazar."),
        AXE("axe", Material.NETHERITE_AXE, "Ağaçları tek vuruşta kırar."),
        SHOVEL("shovel", Material.NETHERITE_SHOVEL, "3x3 alan kazar."),
        SELLAXE("sellaxe", Material.NETHERITE_AXE, "Sandık, varil veya shulker içeriğini satar."),
        HOE("hoe", Material.NETHERITE_HOE, "3x3 olgun ekinleri kırar, yeniden eker ve satar.");

        public final String key;
        public final Material material;
        public final String description;

        ToolType(String key, Material material, String description) {
            this.key = key;
            this.material = material;
            this.description = description;
        }

        public static @Nullable ToolType fromKey(String raw) {
            if (raw == null) return null;
            String k = raw.trim().toLowerCase(Locale.ROOT);
            return switch (k) {
                case "pickaxe", "kazma" -> PICKAXE;
                case "axe", "balta" -> AXE;
                case "shovel", "kurek", "kürek" -> SHOVEL;
                case "sellaxe", "satisbaltasi", "satisbalta" -> SELLAXE;
                case "hoe", "capa", "çapa" -> HOE;
                default -> null;
            };
        }
    }

    private static final Set<Material> SHOVEL_MATERIALS = EnumSet.of(
            Material.DIRT, Material.GRASS_BLOCK, Material.COARSE_DIRT, Material.PODZOL, Material.MYCELIUM,
            Material.ROOTED_DIRT, Material.DIRT_PATH, Material.FARMLAND, Material.MUD, Material.MUDDY_MANGROVE_ROOTS,
            Material.SAND, Material.RED_SAND, Material.GRAVEL, Material.CLAY, Material.SOUL_SAND, Material.SOUL_SOIL,
            Material.SNOW, Material.SNOW_BLOCK, Material.SUSPICIOUS_SAND, Material.SUSPICIOUS_GRAVEL
    );

    private static final Set<Material> CROP_MATERIALS = EnumSet.of(
            Material.WHEAT, Material.CARROTS, Material.POTATOES, Material.BEETROOTS, Material.NETHER_WART
    );

    private NamespacedKey toolTypeKey;
    private NamespacedKey expiresAtKey;
    private YamlConfiguration messagesConfig;
    private final Set<UUID> breakingNow = ConcurrentHashMap.newKeySet();
    private final Map<UUID, BlockFace> lastFace = new ConcurrentHashMap<>();
    private ScheduledTask refreshTask;

    private Object economyProvider;
    private Method depositMethod;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        getConfig().options().copyDefaults(true);
        saveConfig();
        reloadMessages();
        setupEconomy();

        this.toolTypeKey = new NamespacedKey(this, "tool_type");
        this.expiresAtKey = new NamespacedKey(this, "expires_at");

        getServer().getPluginManager().registerEvents(this, this);

        PluginCommand cmd = getCommand("tt");
        if (cmd != null) {
            cmd.setExecutor(this);
            cmd.setTabCompleter(this);
        }

        long refreshSec = Math.max(5L, getConfig().getLong("tools.lore-refresh-seconds", 30L));
        this.refreshTask = getServer().getGlobalRegionScheduler().runAtFixedRate(
                this, task -> refreshAllOnlineTools(), refreshSec * 20L, refreshSec * 20L
        );

        new UpdateChecker(this).checkAsync();
        getComponentLogger().info(Component.text("TudyTools başarıyla yüklendi!", NamedTextColor.AQUA));
    }

    @Override
    public void onDisable() {
        if (refreshTask != null) {
            refreshTask.cancel();
            refreshTask = null;
        }
    }

    private void reloadMessages() {
        ensureLocaleFile("en");
        ensureLocaleFile("tr");
        String locale = getConfig().getString("locale", "en").trim().toLowerCase(Locale.ROOT);
        Path path = getDataPath().resolve("locale").resolve("messages_" + locale + ".yml");
        if (!Files.isRegularFile(path)) {
            path = getDataPath().resolve("locale").resolve("messages_en.yml");
        }
        this.messagesConfig = YamlConfiguration.loadConfiguration(path.toFile());
    }

    private void ensureLocaleFile(String code) {
        String resource = "locale/messages_" + code + ".yml";
        Path path = getDataPath().resolve("locale").resolve("messages_" + code + ".yml");
        if (!Files.isRegularFile(path)) {
            try {
                if (getResource(resource) != null) {
                    saveResource(resource, false);
                }
            } catch (IllegalArgumentException ignored) {
            }
        }
    }

    private void setupEconomy() {
        try {
            Class<?> ecoClass = Class.forName("net.milkbowl.vault.economy.Economy");
            RegisteredServiceProvider<?> rsp = Bukkit.getServicesManager().getRegistration(ecoClass);
            if (rsp != null) {
                this.economyProvider = rsp.getProvider();
                this.depositMethod = ecoClass.getMethod("depositPlayer", OfflinePlayer.class, double.class);
            }
        } catch (ClassNotFoundException | NoSuchMethodException ignored) {
        }
    }

    private double getUnitWorth(Material material) {
        Plugin worthPlugin = Bukkit.getPluginManager().getPlugin("TudyWorth");
        if (worthPlugin == null || !worthPlugin.isEnabled()) return 1.0;
        try {
            Method m = worthPlugin.getClass().getMethod("getUnitWorth", Material.class);
            Object res = m.invoke(worthPlugin, material);
            return res instanceof Number n ? n.doubleValue() : 0.0;
        } catch (ReflectiveOperationException ignored) {
            return 0.0;
        }
    }

    private void deposit(OfflinePlayer player, double amount) {
        if (economyProvider == null) setupEconomy();
        if (economyProvider == null || depositMethod == null || amount <= 0.0) return;
        try {
            depositMethod.invoke(economyProvider, player, amount);
        } catch (ReflectiveOperationException ignored) {
        }
    }

    // ==================== PUBLIC API (Used by TudyShard ShardShop) ====================

    public @Nullable ItemStack createTool(String toolKey, long durationMillis) {
        ToolType type = ToolType.fromKey(toolKey);
        if (type == null || durationMillis <= 0L) return null;
        return buildTool(type, System.currentTimeMillis() + durationMillis);
    }

    public ItemStack buildTool(ToolType type, long expiresAt) {
        ItemStack stack = new ItemStack(type.material);
        ItemMeta meta = stack.getItemMeta();
        if (meta != null) {
            // Keep default vanilla item name (no custom displayName!)
            meta.addEnchant(org.bukkit.enchantments.Enchantment.EFFICIENCY, 5, true);
            meta.addEnchant(org.bukkit.enchantments.Enchantment.UNBREAKING, 3, true);
            meta.addEnchant(org.bukkit.enchantments.Enchantment.MENDING, 1, true);
            PersistentDataContainer pdc = meta.getPersistentDataContainer();
            pdc.set(toolTypeKey, PersistentDataType.STRING, type.key);
            pdc.set(expiresAtKey, PersistentDataType.LONG, expiresAt);
            meta.lore(buildToolLore(type, expiresAt));
            stack.setItemMeta(meta);
        }
        return stack;
    }

    private List<Component> buildToolLore(ToolType type, long expiresAt) {
        long remaining = Math.max(0L, expiresAt - System.currentTimeMillis());
        return List.of(
                Component.text(type.description, NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("Kalan Süre: ", NamedTextColor.GRAY)
                        .append(Component.text(formatDuration(remaining), NamedTextColor.AQUA))
                        .decoration(TextDecoration.ITALIC, false)
        );
    }

    private @Nullable ToolType getToolType(@Nullable ItemStack item) {
        if (item == null || item.getType().isAir() || !item.hasItemMeta()) return null;
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return null;
        String raw = meta.getPersistentDataContainer().get(toolTypeKey, PersistentDataType.STRING);
        return ToolType.fromKey(raw);
    }

    private long getExpiresAt(@Nullable ItemStack item) {
        if (item == null || !item.hasItemMeta()) return -1L;
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return -1L;
        Long val = meta.getPersistentDataContainer().get(expiresAtKey, PersistentDataType.LONG);
        return val != null ? val : -1L;
    }

    private boolean checkAndRefreshTool(Player player, ItemStack item, int slot) {
        ToolType type = getToolType(item);
        if (type == null) return false;
        long expiresAt = getExpiresAt(item);
        if (expiresAt > 0L && System.currentTimeMillis() >= expiresAt) {
            if (slot >= 0) {
                player.getInventory().setItem(slot, null);
            } else {
                player.getInventory().setItemInMainHand(null);
            }
            send(player, "tool-expired");
            return false;
        }
        ItemMeta meta = item.getItemMeta();
        if (meta != null && expiresAt > 0L) {
            meta.lore(buildToolLore(type, expiresAt));
            item.setItemMeta(meta);
        }
        return true;
    }

    private void refreshAllOnlineTools() {
        long now = System.currentTimeMillis();
        for (Player player : Bukkit.getOnlinePlayers()) {
            player.getScheduler().run(this, t -> {
                PlayerInventory inv = player.getInventory();
                for (int i = 0; i < inv.getSize(); i++) {
                    ItemStack item = inv.getItem(i);
                    ToolType type = getToolType(item);
                    if (type == null) continue;
                    long expiresAt = getExpiresAt(item);
                    if (expiresAt > 0L && now >= expiresAt) {
                        inv.setItem(i, null);
                        send(player, "tool-expired");
                    } else if (expiresAt > 0L && item != null) {
                        ItemMeta meta = item.getItemMeta();
                        if (meta != null) {
                            meta.lore(buildToolLore(type, expiresAt));
                            item.setItemMeta(meta);
                        }
                    }
                }
            }, null);
        }
    }

    // ==================== EVENTS ====================

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInteract(PlayerInteractEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) return;
        Player player = event.getPlayer();
        Block block = event.getClickedBlock();
        if (block != null && event.getBlockFace() != BlockFace.SELF) {
            lastFace.put(player.getUniqueId(), event.getBlockFace());
        }

        ItemStack hand = player.getInventory().getItemInMainHand();
        ToolType type = getToolType(hand);
        if (type == null || block == null) return;

        if (type == ToolType.HOE && event.getAction() == Action.RIGHT_CLICK_BLOCK && CROP_MATERIALS.contains(block.getType())) {
            event.setCancelled(true);
            if (!checkAndRefreshTool(player, hand, -1)) return;
            harvestAndSellCrops3x3(player, block, hand);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        Player player = event.getPlayer();
        if (breakingNow.contains(player.getUniqueId())) return;

        ItemStack hand = player.getInventory().getItemInMainHand();
        ToolType type = getToolType(hand);
        if (type == null) return;

        if (!checkAndRefreshTool(player, hand, -1)) {
            event.setCancelled(true);
            return;
        }

        Block block = event.getBlock();

        switch (type) {
            case SELLAXE -> {
                if (isSellableContainer(block.getType())) {
                    event.setCancelled(true);
                    sellContainer(player, block);
                }
            }
            case HOE -> {
                if (CROP_MATERIALS.contains(block.getType())) {
                    event.setCancelled(true);
                    harvestAndSellCrops3x3(player, block, hand);
                }
            }
            case PICKAXE -> breakPickaxe3x3x3(player, block, hand);
            case SHOVEL -> {
                if (isShovelBlock(block.getType())) {
                    breakShovel3x3(player, block, hand);
                }
            }
            case AXE -> {
                if (isLogBlock(block.getType())) {
                    breakTree(player, block, hand);
                }
            }
        }
    }

    private void breakPickaxe3x3x3(Player player, Block origin, ItemStack tool) {
        BlockFace face = lastFace.getOrDefault(player.getUniqueId(), player.getFacing().getOppositeFace());
        int dxDepth = -face.getModX();
        int dyDepth = -face.getModY();
        int dzDepth = -face.getModZ();
        if (dxDepth == 0 && dyDepth == 0 && dzDepth == 0) {
            BlockFace facing = player.getFacing();
            dxDepth = facing.getModX();
            dzDepth = facing.getModZ();
        }

        breakingNow.add(player.getUniqueId());
        try {
            for (int depth = 0; depth < 3; depth++) {
                int cx = origin.getX() + dxDepth * depth;
                int cy = origin.getY() + dyDepth * depth;
                int cz = origin.getZ() + dzDepth * depth;

                for (int a = -1; a <= 1; a++) {
                    for (int b = -1; b <= 1; b++) {
                        int bx = cx;
                        int by = cy;
                        int bz = cz;
                        if (dyDepth != 0) {
                            bx += a;
                            bz += b;
                        } else if (dxDepth != 0) {
                            by += a;
                            bz += b;
                        } else {
                            bx += a;
                            by += b;
                        }

                        if (bx == origin.getX() && by == origin.getY() && bz == origin.getZ()) continue;
                        Block target = origin.getWorld().getBlockAt(bx, by, bz);
                        if (isSafeMultiBreak(target)) {
                            target.breakNaturally(tool);
                        }
                    }
                }
            }
        } finally {
            breakingNow.remove(player.getUniqueId());
        }
    }

    private void breakShovel3x3(Player player, Block origin, ItemStack tool) {
        BlockFace face = lastFace.getOrDefault(player.getUniqueId(), BlockFace.UP);
        boolean verticalPlane = face != BlockFace.UP && face != BlockFace.DOWN;

        breakingNow.add(player.getUniqueId());
        try {
            for (int a = -1; a <= 1; a++) {
                for (int b = -1; b <= 1; b++) {
                    if (a == 0 && b == 0) continue;
                    int bx = origin.getX();
                    int by = origin.getY();
                    int bz = origin.getZ();
                    if (!verticalPlane) {
                        bx += a;
                        bz += b;
                    } else if (face == BlockFace.EAST || face == BlockFace.WEST) {
                        by += a;
                        bz += b;
                    } else {
                        bx += a;
                        by += b;
                    }
                    Block target = origin.getWorld().getBlockAt(bx, by, bz);
                    if (isShovelBlock(target.getType())) {
                        target.breakNaturally(tool);
                    }
                }
            }
        } finally {
            breakingNow.remove(player.getUniqueId());
        }
    }

    private void breakTree(Player player, Block origin, ItemStack tool) {
        int maxLogs = Math.max(1, getConfig().getInt("tools.axe-max-logs", 128));
        Queue<Block> queue = new ArrayDeque<>();
        Set<Block> visited = new HashSet<>();
        queue.add(origin);
        visited.add(origin);

        breakingNow.add(player.getUniqueId());
        try {
            int broken = 0;
            while (!queue.isEmpty() && broken < maxLogs) {
                Block cur = queue.poll();
                if (!cur.equals(origin)) {
                    cur.breakNaturally(tool);
                    broken++;
                }
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dy = 0; dy <= 1; dy++) {
                        for (int dz = -1; dz <= 1; dz++) {
                            if (dx == 0 && dy == 0 && dz == 0) continue;
                            Block nb = cur.getRelative(dx, dy, dz);
                            if (visited.add(nb) && isLogBlock(nb.getType())) {
                                queue.add(nb);
                            }
                        }
                    }
                }
            }
        } finally {
            breakingNow.remove(player.getUniqueId());
        }
    }

    private void sellContainer(Player player, Block block) {
        BlockState state = block.getState();
        if (!(state instanceof Container container)) return;

        Inventory inv = container.getInventory();
        double totalMoney = 0.0;
        int totalItems = 0;

        for (int i = 0; i < inv.getSize(); i++) {
            ItemStack item = inv.getItem(i);
            if (item == null || item.getType().isAir()) continue;

            // If the item inside the container is a Shulker Box, sell its contents instead of the shulker box itself
            if (item.getItemMeta() instanceof org.bukkit.inventory.meta.BlockStateMeta bsm
                    && bsm.getBlockState() instanceof org.bukkit.block.ShulkerBox shulker) {
                Inventory shulkerInv = shulker.getInventory();
                boolean modified = false;
                for (int s = 0; s < shulkerInv.getSize(); s++) {
                    ItemStack inner = shulkerInv.getItem(s);
                    if (inner == null || inner.getType().isAir()) continue;
                    double innerUnit = getUnitWorth(inner.getType());
                    if (innerUnit > 0.0) {
                        totalMoney += innerUnit * inner.getAmount();
                        totalItems += inner.getAmount();
                        shulkerInv.setItem(s, null);
                        modified = true;
                    }
                }
                if (modified) {
                    bsm.setBlockState(shulker);
                    item.setItemMeta(bsm);
                    inv.setItem(i, item);
                }
                continue;
            }

            double unit = getUnitWorth(item.getType());
            if (unit > 0.0) {
                totalMoney += unit * item.getAmount();
                totalItems += item.getAmount();
                inv.setItem(i, null);
            }
        }

        if (totalItems > 0 && totalMoney > 0.0) {
            deposit(player, totalMoney);
            send(player, "container-sold",
                    Placeholder.unparsed("count", String.valueOf(totalItems)),
                    Placeholder.unparsed("total", formatShort(totalMoney)));
            player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.2f);
        } else {
            send(player, "container-empty");
        }
    }

    private void harvestAndSellCrops3x3(Player player, Block center, ItemStack tool) {
        double totalMoney = 0.0;
        int totalHarvested = 0;

        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                Block b = center.getRelative(dx, 0, dz);
                if (!CROP_MATERIALS.contains(b.getType())) continue;
                if (!(b.getBlockData() instanceof Ageable ageable)) continue;
                if (ageable.getAge() < ageable.getMaximumAge()) continue;

                Collection<ItemStack> drops = b.getDrops(tool, player);
                for (ItemStack drop : drops) {
                    if (drop == null || drop.getType().isAir()) continue;
                    double unit = getUnitWorth(drop.getType());
                    if (unit > 0.0) {
                        totalMoney += unit * drop.getAmount();
                    }
                }
                // Replant immediately at age 0
                ageable.setAge(0);
                b.setBlockData(ageable);
                totalHarvested++;
            }
        }

        if (totalHarvested > 0) {
            if (totalMoney > 0.0) {
                deposit(player, totalMoney);
            }
            send(player, "crops-sold",
                    Placeholder.unparsed("count", String.valueOf(totalHarvested)),
                    Placeholder.unparsed("total", formatShort(totalMoney)));
            player.playSound(player.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.7f, 1.3f);
        }
    }

    private boolean isSafeMultiBreak(Block block) {
        Material m = block.getType();
        if (m.isAir() || block.isLiquid()) return false;
        if (m.getHardness() < 0.0f) return false; // Bedrock, barriers, end portal frame
        if (block.getState() instanceof Container) return false;
        return true;
    }

    private boolean isShovelBlock(Material m) {
        return SHOVEL_MATERIALS.contains(m) || m.name().endsWith("_CONCRETE_POWDER");
    }

    private boolean isLogBlock(Material m) {
        String n = m.name();
        return n.endsWith("_LOG") || n.endsWith("_WOOD") || n.endsWith("_STEM") || n.endsWith("_HYPHAE");
    }

    private boolean isSellableContainer(Material m) {
        return m == Material.CHEST || m == Material.TRAPPED_CHEST || m == Material.BARREL
                || m == Material.SHULKER_BOX || m.name().endsWith("_SHULKER_BOX");
    }

    // ==================== COMMANDS ====================

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (!sender.hasPermission("tudytools.admin")) {
            send(sender, "no-permission");
            return true;
        }
        if (args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            reloadConfig();
            reloadMessages();
            send(sender, "reloaded");
            return true;
        }
        if (args.length < 3) {
            send(sender, "usage");
            return true;
        }

        Player target = Bukkit.getPlayerExact(args[0]);
        if (target == null) {
            target = Bukkit.getPlayer(args[0]);
        }
        if (target == null || !target.isOnline()) {
            send(sender, "player-not-found", Placeholder.unparsed("target", args[0]));
            return true;
        }

        ToolType type = ToolType.fromKey(args[1]);
        if (type == null) {
            send(sender, "invalid-tool");
            return true;
        }

        long durationMs = parseDurationMillis(args[2]);
        if (durationMs <= 0L) {
            send(sender, "invalid-duration");
            return true;
        }

        ItemStack tool = buildTool(type, System.currentTimeMillis() + durationMs);
        Map<Integer, ItemStack> overflow = target.getInventory().addItem(tool);
        for (ItemStack drop : overflow.values()) {
            target.getWorld().dropItemNaturally(target.getLocation(), drop);
        }

        String durStr = formatDuration(durationMs);
        send(sender, "tool-given",
                Placeholder.unparsed("target", target.getName()),
                Placeholder.unparsed("tool", type.key),
                Placeholder.unparsed("duration", durStr));
        send(target, "tool-received",
                Placeholder.unparsed("tool", type.key),
                Placeholder.unparsed("duration", durStr));
        return true;
    }

    @Override
    public @Nullable List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (!sender.hasPermission("tudytools.admin")) return List.of();
        String cur = args[args.length - 1].toLowerCase(Locale.ROOT);
        if (args.length == 1) {
            List<String> out = new ArrayList<>();
            if ("reload".startsWith(cur)) out.add("reload");
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (p.getName().toLowerCase(Locale.ROOT).startsWith(cur)) out.add(p.getName());
            }
            return out;
        }
        if (args.length == 2 && !"reload".equalsIgnoreCase(args[0])) {
            return List.of("pickaxe", "axe", "shovel", "sellaxe", "hoe").stream()
                    .filter(s -> s.startsWith(cur)).toList();
        }
        if (args.length == 3 && !"reload".equalsIgnoreCase(args[0])) {
            return List.of("30m", "1h", "12h", "1d", "7d").stream()
                    .filter(s -> s.startsWith(cur)).toList();
        }
        return List.of();
    }

    // ==================== HELPERS ====================

    public static long parseDurationMillis(String raw) {
        if (raw == null || raw.isBlank()) return -1L;
        Matcher m = DURATION_PART.matcher(raw.trim());
        long total = 0L;
        boolean matched = false;
        while (m.find()) {
            matched = true;
            long val = Long.parseLong(m.group(1));
            String unit = m.group(2).toLowerCase(Locale.ROOT);
            total += switch (unit) {
                case "gun", "gün", "g", "d" -> val * 86_400_000L;
                case "saat", "h" -> val * 3_600_000L;
                case "dk", "m" -> val * 60_000L;
                default -> val * 1_000L;
            };
        }
        return matched ? total : -1L;
    }

    public static String formatDuration(long ms) {
        if (ms <= 0L) return "Süresi Doldu";
        long totalSec = (ms + 999L) / 1000L;
        long days = totalSec / 86400;
        long hours = (totalSec % 86400) / 3600;
        long mins = (totalSec % 3600) / 60;
        long secs = totalSec % 60;
        if (days > 0) return days + "g " + hours + "s";
        if (hours > 0) return hours + "s " + mins + "dk";
        if (mins > 0) return mins + "dk " + secs + "sn";
        return secs + "sn";
    }

    private String formatShort(double amount) {
        if (amount >= 1_000_000_000_000.0) return FMT.format(amount / 1_000_000_000_000.0) + "T";
        if (amount >= 1_000_000_000.0) return FMT.format(amount / 1_000_000_000.0) + "B";
        if (amount >= 1_000_000.0) return FMT.format(amount / 1_000_000.0) + "M";
        if (amount >= 1_000.0) return FMT.format(amount / 1_000.0) + "K";
        return FMT.format(amount);
    }

    private void send(CommandSender sender, String key, TagResolver... resolvers) {
        String base = "messages." + key;
        String type = messagesConfig.getString(base + ".type", "CHAT").trim().toUpperCase(Locale.ROOT);
        String textRaw = messagesConfig.getString(base + ".text", "");
        if (textRaw == null || textRaw.isBlank()) return;
        Component comp = MM.deserialize(textRaw, resolvers);
        if (!(sender instanceof Player player)) {
            sender.sendMessage(comp);
            return;
        }
        switch (type) {
            case "ACTIONBAR" -> player.sendActionBar(comp);
            case "TITLE" -> {
                String sub = messagesConfig.getString(base + ".subtitle", "");
                player.showTitle(Title.title(comp, MM.deserialize(sub != null ? sub : "", resolvers),
                        Title.Times.times(Duration.ofMillis(200), Duration.ofMillis(1800), Duration.ofMillis(300))));
            }
            default -> player.sendMessage(comp);
        }
    }
}
