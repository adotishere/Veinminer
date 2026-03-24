package com.DoubleBackflip;

import net.fabricmc.api.ModInitializer;
import net.minecraft.registry.tag.BlockTags;
import java.util.UUID;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.util.*;
import java.util.stream.Collectors;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.LoreComponent;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.inventory.Inventory;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.BlockItem;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.ScreenHandlerType;
import net.minecraft.screen.SimpleNamedScreenHandlerFactory;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.state.property.Properties;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;

public class Veinminer implements ModInitializer {

    private static class Config {
        public int maxVeinSize = 250;
        public boolean creativeEnabled = false;
        public boolean easyTrees = false;
        public boolean requireSneak = false;
        public Set<String> veinBlocks = new LinkedHashSet<>();
        public Map<String, Mode> playerModes = new HashMap<>();
    }

    private static Config CONFIG = new Config();
    private static final File CONFIG_FILE = FabricLoader.getInstance().getConfigDir().resolve("Veinminer.json").toFile();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private static final Set<BlockPos> PLAYER_PLACED = new HashSet<>();
    private static final Set<UUID> AWAITING_INPUT = new HashSet<>();

    private final Queue<ScheduledBreak> breakQueue = new ArrayDeque<>();
    private final Map<ServerPlayerEntity, Integer> playerVeinCounter = new HashMap<>();
    private boolean isInternalBreaking = false;

    public enum Mode {
        VEIN("Veinminer"), TREE("Treecapitator"), BOTH("Vein & Tree"), ALL("All-Block"), OFF("Disabled");
        public final String label;
        Mode(String label) { this.label = label; }
    }

    // Added origin BlockPos to track where the first block was broken
    private record ScheduledBreak(ServerPlayerEntity player, ServerWorld world, Iterator<BlockPos> iter, ItemStack initialItem, BlockPos origin) {}

    @Override
    public void onInitialize() {
        loadConfig();

        ServerMessageEvents.ALLOW_CHAT_MESSAGE.register((message, sender, params) -> {
            if (AWAITING_INPUT.contains(sender.getUuid())) {
                try {
                    CONFIG.maxVeinSize = Math.max(1, Integer.parseInt(message.getContent().getString().trim()));
                    sender.sendMessage(Text.literal("§aMax blocks set to: §f" + CONFIG.maxVeinSize), false);
                    saveConfig();
                } catch (Exception e) { sender.sendMessage(Text.literal("§cInvalid number."), false); }
                AWAITING_INPUT.remove(sender.getUuid());
                return false;
            }
            return true;
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (!breakQueue.isEmpty()) {
                for (int i = 0; i < 40 && !breakQueue.isEmpty(); i++) {
                    ScheduledBreak sb = breakQueue.poll();
                    breakNextBlockImmediate(sb.player, sb.world, sb.iter, sb.initialItem, sb.origin);
                }
            }
        });

        UseBlockCallback.EVENT.register((player, world, hand, hitResult) -> {
            if (!world.isClient() && player.getStackInHand(hand).getItem() instanceof BlockItem) {
                PLAYER_PLACED.add(hitResult.getBlockPos().offset(hitResult.getSide()));
            }
            return ActionResult.PASS;
        });

        PlayerBlockBreakEvents.AFTER.register((world, player, pos, state, blockEntity) -> {
            if (world.isClient() || !(player instanceof ServerPlayerEntity serverPlayer) || isInternalBreaking) return;

            if (CONFIG.requireSneak && !serverPlayer.isSneaking()) return;

            boolean isCreative = serverPlayer.isCreative();
            if (isCreative && !CONFIG.creativeEnabled) return;

            Mode mode = CONFIG.playerModes.getOrDefault(serverPlayer.getUuidAsString(), Mode.BOTH);
            if (mode == Mode.OFF || PLAYER_PLACED.contains(pos)) return;

            if (!isCreative && state.isToolRequired() && !serverPlayer.canHarvest(state)) return;

            String blockId = Registries.BLOCK.getId(state.getBlock()).toString();
            boolean isLog = blockId.endsWith("_log") || blockId.endsWith("_wood");
            boolean isLeaf = isLeaf(state);

            boolean leafCanTrigger = mode == Mode.ALL || CONFIG.veinBlocks.contains(blockId);
            if (isLeaf && !leafCanTrigger) return;

            boolean valid = switch (mode) {
                case ALL -> true;
                case VEIN -> CONFIG.veinBlocks.contains(blockId);
                case TREE -> isLog || (isLeaf && leafCanTrigger);
                case BOTH -> CONFIG.veinBlocks.contains(blockId) || isLog;
                default -> false;
            };

            if (valid) {
                Set<BlockPos> connected = findConnectedBlocks((ServerWorld) world, pos, state.getBlock(), CONFIG.maxVeinSize, mode, blockId);
                connected.remove(pos);
                if (!connected.isEmpty()) {
                    playerVeinCounter.put(serverPlayer, 1);
                    List<BlockPos> list = new ArrayList<>(connected);
                    // Pass current pos as the 'origin' for teleporting drops
                    breakQueue.add(new ScheduledBreak(serverPlayer, (ServerWorld) world, list.iterator(), serverPlayer.getMainHandStack().copy(), pos));
                }
            }
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            dispatcher.register(CommandManager.literal("VeinMiner")
                .requires(CommandManager.requirePermissionLevel(CommandManager.OWNERS_CHECK))
                .executes(ctx -> { openMainMenu(ctx.getSource().getPlayerOrThrow()); return 1; }));
        });
    }

    private void breakNextBlockImmediate(ServerPlayerEntity player, ServerWorld world, Iterator<BlockPos> iter, ItemStack initialItem, BlockPos origin) {
        if (!iter.hasNext()) return;

        BlockPos pos = iter.next();
        BlockState state = world.getBlockState(pos);

        if (state.isAir()) {
            if (iter.hasNext()) breakQueue.add(new ScheduledBreak(player, world, iter, initialItem, origin));
            return;
        }

        ItemStack currentTool = player.getMainHandStack();
        boolean isCreative = player.isCreative();

        if (!isCreative) {
            boolean wasEmpty = initialItem.isEmpty();
            if (wasEmpty) { if (!currentTool.isEmpty()) return; }
            else { if (currentTool.isEmpty() || currentTool.getItem() != initialItem.getItem()) return; }
        }

        int brokenCount = playerVeinCounter.getOrDefault(player, 0);
        if (brokenCount >= CONFIG.maxVeinSize) return;

        if (!isCreative && state.isToolRequired() && !player.canHarvest(state)) return;

        String blockId = Registries.BLOCK.getId(state.getBlock()).toString();
        boolean isOre = CONFIG.veinBlocks.contains(blockId);
        boolean isLeafBlock = isLeaf(state);

        isInternalBreaking = true;
        boolean success = player.interactionManager.tryBreakBlock(pos);

        if (success) {
            // Teleport item drops to origin if the broken block was an ore
            if (isOre) {
                world.getEntitiesByClass(ItemEntity.class, new Box(pos), item -> true).forEach(item -> {
                    item.refreshPositionAndAngles(origin.getX() + 0.5, origin.getY() + 0.5, origin.getZ() + 0.5, item.getYaw(), item.getPitch());
                });
            }

            if (!isCreative && !currentTool.isEmpty() && currentTool.isDamageable()) {
                if (isLeafBlock) {
                    currentTool.setDamage(Math.max(0, currentTool.getDamage() - 1));
                } else {
                    currentTool.damage(1, world, player, (item) ->
                        player.sendEquipmentBreakStatus(item, EquipmentSlot.MAINHAND)
                    );
                }
            }

            playerVeinCounter.put(player, brokenCount + 1);
            if (iter.hasNext()) {
                breakQueue.add(new ScheduledBreak(player, world, iter, initialItem, origin));
            }
        }
        isInternalBreaking = false;
    }

    private Set<BlockPos> findConnectedBlocks(ServerWorld world, BlockPos start, Block target, int max, Mode mode, String initialId) {
        Set<BlockPos> found = new LinkedHashSet<>();
        Queue<BlockPos> queue = new LinkedList<>();
        List<BlockPos> logPositions = new ArrayList<>();

        queue.add(start);
        found.add(start);

        String woodType = (mode == Mode.TREE || mode == Mode.BOTH || mode == Mode.ALL) && initialId.contains(":")
                          ? initialId.split(":")[1].split("_")[0] : "none";

        while (!queue.isEmpty() && found.size() < max) {
            BlockPos curr = queue.poll();
            BlockState currState = world.getBlockState(curr);

            String idString = Registries.BLOCK.getId(currState.getBlock()).toString();
            boolean currIsLog = idString.endsWith("_log") || idString.endsWith("_wood") || currState.isOf(target);
            boolean currIsLeaf = isLeaf(currState);

            if (currIsLog) logPositions.add(curr);

            for (BlockPos next : BlockPos.iterate(curr.add(-1, -1, -1), curr.add(1, 1, 1))) {
                BlockPos immutableNext = next.toImmutable();
                if (found.contains(immutableNext)) continue;

                BlockState nextState = world.getBlockState(immutableNext);
                String nextId = Registries.BLOCK.getId(nextState.getBlock()).toString();

                boolean nextIsLog = nextId.endsWith("_log") || nextId.endsWith("_wood") || nextState.isOf(target);
                boolean nextIsLeaf = isLeaf(nextState) && (CONFIG.easyTrees || nextId.contains(woodType));

                if (currIsLeaf && nextIsLog && !CONFIG.easyTrees && mode != Mode.ALL) continue;

                if (mode == Mode.ALL) {
                    if (nextIsLog || nextIsLeaf || nextState.isOf(target)) {
                        found.add(immutableNext);
                        queue.add(immutableNext);
                    }
                    continue;
                }

                if (nextIsLog) {
                    found.add(immutableNext);
                    queue.add(immutableNext);
                }
                else if (nextIsLeaf && (mode == Mode.TREE || mode == Mode.BOTH)) {
                    boolean validLeaf = false;

                    if (CONFIG.easyTrees) {
                        validLeaf = true;
                    } else if (nextState.contains(Properties.DISTANCE_1_7)) {
                        int nDist = nextState.get(Properties.DISTANCE_1_7);
                        if (currIsLog && nDist == 1) {
                            validLeaf = true;
                        } else if (!currIsLog && currState.contains(Properties.DISTANCE_1_7)) {
                            validLeaf = nDist > currState.get(Properties.DISTANCE_1_7);
                        }
                    }

                    if (validLeaf) {
                        for (BlockPos logPos : logPositions) {
                            if (immutableNext.getManhattanDistance(logPos) <= 6) {
                                found.add(immutableNext);
                                queue.add(immutableNext);
                                break;
                            }
                        }
                    }
                }
                else if (!isLeaf(nextState) && nextState.isOf(target) && mode != Mode.TREE) {
                    found.add(immutableNext);
                    queue.add(immutableNext);
                }
            }
        }
        return found;
    }

    private boolean isLeaf(BlockState state) {
        return state.isIn(BlockTags.LEAVES) || Registries.BLOCK.getId(state.getBlock()).toString().endsWith("_leaves");
    }

    private void loadConfig() {
        if (CONFIG_FILE.exists()) {
            try (FileReader reader = new FileReader(CONFIG_FILE)) {
                CONFIG = GSON.fromJson(reader, Config.class);
            } catch (Exception e) { e.printStackTrace(); }
        } else {
            CONFIG.veinBlocks.addAll(Arrays.asList(
                "minecraft:coal_ore", "minecraft:deepslate_coal_ore", "minecraft:iron_ore", "minecraft:deepslate_iron_ore", "minecraft:raw_iron_block",
                "minecraft:copper_ore", "minecraft:deepslate_copper_ore", "minecraft:raw_copper_block", "minecraft:gold_ore", "minecraft:deepslate_gold_ore",
                "minecraft:nether_gold_ore", "minecraft:raw_gold_block", "minecraft:redstone_ore", "minecraft:deepslate_redstone_ore",
                "minecraft:emerald_ore", "minecraft:deepslate_emerald_ore", "minecraft:lapis_ore", "minecraft:deepslate_lapis_ore",
                "minecraft:diamond_ore", "minecraft:deepslate_diamond_ore", "minecraft:nether_quartz_ore", "minecraft:nether_ancient_debris"
            ));
            saveConfig();
        }
    }

    private void saveConfig() {
        try (FileWriter writer = new FileWriter(CONFIG_FILE)) {
            GSON.toJson(CONFIG, writer);
        } catch (Exception e) { e.printStackTrace(); }
    }

    private void openMainMenu(ServerPlayerEntity player) {
        SimpleInventory inv = new SimpleInventory(9);
        inv.setStack(0, createGuiItem(Items.COMMAND_BLOCK, false, "§6Change Modes"));
        inv.setStack(1, createGuiItem(Items.OAK_SIGN, false, "§bMax Blocks: §f" + CONFIG.maxVeinSize, "§7Set to 1 to disable."));
        inv.setStack(2, createGuiItem(Items.GRASS_BLOCK, false, "§aEdit Vein Ores"));

        inv.setStack(4, createGuiItem(CONFIG.easyTrees ? Items.OAK_SAPLING : Items.DEAD_BUSH, CONFIG.easyTrees,
            "§eEasy Trees: " + (CONFIG.easyTrees ? "§aON" : "§cOFF"),
            "§7Leaves trigger without matching species.", "§7Allows leaf-to-log spreading."));

        inv.setStack(5, createGuiItem(CONFIG.requireSneak ? Items.GOLDEN_BOOTS : Items.IRON_BOOTS, CONFIG.requireSneak,
            "§fRequire Sneak: " + (CONFIG.requireSneak ? "§aON" : "§cOFF"),
            "§7Only vein mines while crouching."));

        inv.setStack(6, createGuiItem(CONFIG.creativeEnabled ? Items.NETHER_STAR : Items.FIREWORK_STAR, CONFIG.creativeEnabled,
            "§dCreative Mode: " + (CONFIG.creativeEnabled ? "§aON" : "§cOFF"),
            "§7Enable vein miner in creative."));

        inv.setStack(8, createGuiItem(Items.BARRIER, false, "§cClose Menu"));

        player.openHandledScreen(new SimpleNamedScreenHandlerFactory((syncId, playerInv, p) ->
            new GenericVeinerHandler(ScreenHandlerType.GENERIC_9X1, syncId, playerInv, inv, (slot) -> {
                switch (slot) {
                    case 0 -> openModeMenu(player);
                    case 1 -> { AWAITING_INPUT.add(player.getUuid()); player.closeHandledScreen(); player.sendMessage(Text.literal("§eEnter max blocks in chat:"), false); }
                    case 2 -> openBlockListMenu(player);
                    case 4 -> { CONFIG.easyTrees = !CONFIG.easyTrees; saveConfig(); openMainMenu(player); }
                    case 5 -> { CONFIG.requireSneak = !CONFIG.requireSneak; saveConfig(); openMainMenu(player); }
                    case 6 -> { CONFIG.creativeEnabled = !CONFIG.creativeEnabled; saveConfig(); openMainMenu(player); }
                    case 8 -> player.closeHandledScreen();
                }
            }), Text.literal("Veiner Main Menu")));
    }

    private void openModeMenu(ServerPlayerEntity player) {
        SimpleInventory inv = new SimpleInventory(9);
        Mode cur = CONFIG.playerModes.getOrDefault(player.getUuidAsString(), Mode.BOTH);
        inv.setStack(0, createGuiItem(cur == Mode.VEIN ? Items.GOLD_ORE : Items.IRON_ORE, cur == Mode.VEIN, "Vein Only"));
        inv.setStack(2, createGuiItem(cur == Mode.TREE ? Items.BIRCH_LOG : Items.OAK_LOG, cur == Mode.TREE, "Tree Only"));
        inv.setStack(4, createGuiItem(cur == Mode.BOTH ? Items.GOLD_BLOCK : Items.IRON_BLOCK, cur == Mode.BOTH, "§eVein & Tree"));
        inv.setStack(6, createGuiItem(cur == Mode.ALL ? Items.REPEATING_COMMAND_BLOCK : Items.COMMAND_BLOCK, cur == Mode.ALL, "All Mode"));
        inv.setStack(8, createGuiItem(Items.ARROW, false, "§7Back"));

        player.openHandledScreen(new SimpleNamedScreenHandlerFactory((syncId, playerInv, p) ->
            new GenericVeinerHandler(ScreenHandlerType.GENERIC_9X1, syncId, playerInv, inv, (slot) -> {
                if (slot == 8) { openMainMenu(player); return; }
                Mode next = switch(slot) { case 0 -> Mode.VEIN; case 2 -> Mode.TREE; case 4 -> Mode.BOTH; case 6 -> Mode.ALL; default -> null; };
                if (next != null) { CONFIG.playerModes.put(player.getUuidAsString(), next); saveConfig(); openModeMenu(player); }
            }), Text.literal("Select Mode")));
    }

    private void openBlockListMenu(ServerPlayerEntity player) {
        SimpleInventory inv = new SimpleInventory(54);
        List<String> list = new ArrayList<>(CONFIG.veinBlocks);
        for (int i = 0; i < Math.min(list.size(), 45); i++) {
            Block b = Registries.BLOCK.get(Identifier.of(list.get(i)));
            inv.setStack(i, createGuiItem(b.asItem(), false, "§f" + list.get(i), "§cClick to Remove"));
        }
        inv.setStack(53, createGuiItem(Items.ARROW, false, "§7Back"));

        player.openHandledScreen(new SimpleNamedScreenHandlerFactory((syncId, playerInv, p) ->
            new GenericVeinerHandler(ScreenHandlerType.GENERIC_9X6, syncId, playerInv, inv, (slot) -> {
                if (slot == 53) { openMainMenu(player); return; }
                ItemStack stack = inv.getStack(slot);
                if (!stack.isEmpty()) {
                    String id = Registries.BLOCK.getId(Block.getBlockFromItem(stack.getItem())).toString();
                    CONFIG.veinBlocks.remove(id); saveConfig(); openBlockListMenu(player);
                }
            }) {
                @Override
                public ItemStack quickMove(PlayerEntity playerEntity, int index) {
                    if (index >= 54) {
                        ItemStack stack = this.getSlot(index).getStack();
                        if (stack.getItem() instanceof BlockItem) {
                            String id = Registries.BLOCK.getId(Block.getBlockFromItem(stack.getItem())).toString();
                            CONFIG.veinBlocks.add(id); saveConfig(); openBlockListMenu((ServerPlayerEntity) playerEntity);
                        }
                    }
                    return ItemStack.EMPTY;
                }
            }, Text.literal("Shift-Click to Add Block")));
    }

    private ItemStack createGuiItem(net.minecraft.item.ItemConvertible item, boolean glint, String name, String... lore) {
        ItemStack stack = new ItemStack(item);
        stack.set(DataComponentTypes.CUSTOM_NAME, Text.literal(name));
        if (glint) stack.set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true);
        if (lore.length > 0) {
            List<Text> lines = Arrays.stream(lore).map(Text::literal).collect(Collectors.toList());
            stack.set(DataComponentTypes.LORE, new LoreComponent(lines));
        }
        return stack;
    }

    private static class GenericVeinerHandler extends ScreenHandler {
        private final Inventory inventory;
        private final java.util.function.Consumer<Integer> clickCallback;
        public GenericVeinerHandler(ScreenHandlerType<?> type, int syncId, PlayerInventory pInv, Inventory inv, java.util.function.Consumer<Integer> callback) {
            super(type, syncId); this.inventory = inv; this.clickCallback = callback;
            int rows = inv.size() / 9;
            for (int r = 0; r < rows; r++) for (int c = 0; c < 9; c++) this.addSlot(new Slot(inv, c + r * 9, 8 + c * 18, 18 + r * 18));
            int invY = 32 + (rows * 18);
            for (int r = 0; r < 3; r++) for (int c = 0; c < 9; c++) this.addSlot(new Slot(pInv, c + r * 9 + 9, 8 + c * 18, invY + r * 18));
            for (int c = 0; c < 9; c++) this.addSlot(new Slot(pInv, c, 8 + c * 18, invY + 58));
        }
        @Override public void onSlotClick(int slotIndex, int button, SlotActionType actionType, PlayerEntity player) {
            if (slotIndex >= 0 && slotIndex < inventory.size() && actionType != SlotActionType.QUICK_MOVE) clickCallback.accept(slotIndex);
            else super.onSlotClick(slotIndex, button, actionType, player);
        }
        @Override public boolean canUse(PlayerEntity player) { return true; }
        @Override public ItemStack quickMove(PlayerEntity player, int index) { return ItemStack.EMPTY; }
    }
}