package ru.smartstoragebot;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.ChestBlock;
import net.minecraft.block.BarrelBlock;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.LootableContainerBlockEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.World;

import java.util.*;

import static net.minecraft.server.command.CommandManager.literal;

public class SmartStorageBot implements ModInitializer {
    private static final int RADIUS = 16;
    private static final int MAX_SCAN_BLOCKS = (RADIUS * 2 + 1) * (RADIUS * 2 + 1) * 9;
    private static final Map<UUID, ScanSnapshot> SNAPSHOTS = new HashMap<>();

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            dispatcher.register(literal("storage")
                .then(literal("scan").executes(ctx -> scan(ctx.getSource())))
                .then(literal("status").executes(ctx -> status(ctx.getSource())))
                .then(literal("sort").executes(ctx -> sort(ctx.getSource())))
                .then(literal("stop").executes(ctx -> {
                    ServerPlayerEntity p = ctx.getSource().getPlayerOrThrow();
                    SNAPSHOTS.remove(p.getUuid());
                    ctx.getSource().sendFeedback(() -> Text.literal("SmartStorageBot: снимок удалён; активных задач нет."), false);
                    return 1;
                }))
            );
        });
    }

    private static int scan(ServerCommandSource source) throws Exception {
        ServerPlayerEntity player = source.getPlayerOrThrow();
        World world = player.getWorld();
        List<ContainerRef> containers = findContainers(world, player.getBlockPos(), RADIUS);
        Map<String, Integer> counts = new TreeMap<>();
        int slots = 0;
        for (ContainerRef ref : containers) {
            Inventory inv = ref.inventory;
            slots += inv.size();
            for (int i = 0; i < inv.size(); i++) {
                ItemStack stack = inv.getStack(i);
                if (!stack.isEmpty()) counts.merge(itemId(stack), stack.getCount(), Integer::sum);
            }
        }
        SNAPSHOTS.put(player.getUuid(), new ScanSnapshot(containers, counts, slots, world.getTime()));
        source.sendFeedback(() -> Text.literal("SmartStorageBot: найдено контейнеров: " + containers.size()
            + ", слотов: " + slots + ", разных предметов: " + counts.size()
            + ". Снимок создан. Команда /storage sort начнёт сортировку."), false);
        return containers.size();
    }

    private static int status(ServerCommandSource source) {
        ServerPlayerEntity player = source.getPlayerOrThrow();
        ScanSnapshot snap = SNAPSHOTS.get(player.getUuid());
        if (snap == null) {
            source.sendFeedback(() -> Text.literal("Сначала выполни /storage scan."), false);
            return 0;
        }
        source.sendFeedback(() -> Text.literal("Снимок: " + snap.containers.size()
            + " контейнеров, " + snap.itemCounts.size() + " типов предметов. "
            + "Изменения после сканирования не учитываются — перед сортировкой пересканируй."), false);
        return 1;
    }

    private static int sort(ServerCommandSource source) throws Exception {
        ServerPlayerEntity player = source.getPlayerOrThrow();
        World world = player.getWorld();
        // Re-scan immediately to avoid relying on stale inventory references.
        List<ContainerRef> containers = findContainers(world, player.getBlockPos(), RADIUS);
        if (containers.size() < 2) {
            source.sendFeedback(() -> Text.literal("Нужно минимум два доступных контейнера в радиусе " + RADIUS + " блоков."), false);
            return 0;
        }

        // Category destination is chosen from existing contents. Empty containers are not
        // assigned automatically in this starter build, avoiding unexpected chest labeling.
        Map<Category, ContainerRef> destinations = inferDestinations(containers);
        int moved = 0;
        int examined = 0;

        // Snapshot stacks first; then move only between inventories in the scan set.
        for (ContainerRef sourceRef : containers) {
            Inventory src = sourceRef.inventory;
            for (int slot = 0; slot < src.size(); slot++) {
                ItemStack original = src.getStack(slot);
                if (original.isEmpty()) continue;
                examined++;
                Category category = categorize(original);
                ContainerRef target = destinations.get(category);
                if (target == null || target.pos.equals(sourceRef.pos)) continue;

                ItemStack moving = original.copy();
                for (int targetSlot = 0; targetSlot < target.inventory.size() && !moving.isEmpty(); targetSlot++) {
                    ItemStack existing = target.inventory.getStack(targetSlot);
                    if (!existing.isEmpty() && ItemStack.areItemsAndComponentsEqual(existing, moving)) {
                        int room = Math.min(existing.getMaxCount(), target.inventory.getMaxCountPerStack()) - existing.getCount();
                        if (room > 0) {
                            int amount = Math.min(room, moving.getCount());
                            existing.increment(amount);
                            moving.decrement(amount);
                        }
                    }
                }
                for (int targetSlot = 0; targetSlot < target.inventory.size() && !moving.isEmpty(); targetSlot++) {
                    if (target.inventory.getStack(targetSlot).isEmpty()) {
                        int amount = Math.min(moving.getCount(), target.inventory.getMaxCountPerStack());
                        ItemStack placed = moving.copy();
                        placed.setCount(amount);
                        target.inventory.setStack(targetSlot, placed);
                        moving.decrement(amount);
                    }
                }
                int transferred = original.getCount() - moving.getCount();
                if (transferred > 0) {
                    original.decrement(transferred);
                    if (original.isEmpty()) src.setStack(slot, ItemStack.EMPTY);
                    moved += transferred;
                }
            }
        }
        for (ContainerRef ref : containers) ref.inventory.markDirty();
        final int movedFinal = moved, examinedFinal = examined;
        source.sendFeedback(() -> Text.literal("SmartStorageBot: сортировка завершена. Проверено стеков: "
            + examinedFinal + ", перемещено предметов: " + movedFinal
            + ". Категории без найденного контейнера оставлены на месте."), false);
        return moved;
    }

    private static List<ContainerRef> findContainers(World world, BlockPos center, int radius) {
        List<ContainerRef> found = new ArrayList<>();
        Set<BlockPos> seen = new HashSet<>();
        int minY = Math.max(world.getBottomY(), center.getY() - 4);
        int maxY = Math.min(world.getTopY() - 1, center.getY() + 4);
        for (int x = center.getX() - radius; x <= center.getX() + radius; x++) {
            for (int z = center.getZ() - radius; z <= center.getZ() + radius; z++) {
                for (int y = minY; y <= maxY; y++) {
                    BlockPos pos = new BlockPos(x, y, z);
                    if (!world.isChunkLoaded(pos)) continue;
                    BlockEntity be = world.getBlockEntity(pos);
                    if (!(be instanceof Inventory inventory)) continue;
                    if (!(world.getBlockState(pos).getBlock() instanceof ChestBlock
                        || world.getBlockState(pos).getBlock() instanceof BarrelBlock)) continue;
                    if (!seen.add(pos.toImmutable())) continue;
                    found.add(new ContainerRef(pos.toImmutable(), inventory));
                }
            }
        }
        return found;
    }

    private static Map<Category, ContainerRef> inferDestinations(List<ContainerRef> containers) {
        Map<Category, Map<ContainerRef, Integer>> scores = new EnumMap<>(Category.class);
        for (Category c : Category.values()) scores.put(c, new HashMap<>());
        for (ContainerRef ref : containers) {
            for (int i = 0; i < ref.inventory.size(); i++) {
                ItemStack stack = ref.inventory.getStack(i);
                if (!stack.isEmpty()) scores.get(categorize(stack)).merge(ref, stack.getCount(), Integer::sum);
            }
        }
        Map<Category, ContainerRef> result = new EnumMap<>(Category.class);
        for (Category c : Category.values()) {
            scores.get(c).entrySet().stream().max(Map.Entry.comparingByValue())
                .ifPresent(e -> result.put(c, e.getKey()));
        }
        return result;
    }

    private static Category categorize(ItemStack stack) {
        String id = itemId(stack);
        String path = id.substring(id.indexOf(':') + 1);
        if (path.contains("ender_pearl") || path.contains("eye_of_ender") || path.contains("shulker")) return Category.ENDER;
        if (path.contains("sword") || path.contains("bow") || path.contains("crossbow")
            || path.contains("trident") || path.contains("shield") || path.contains("armor")
            || path.contains("_pickaxe") || path.contains("_axe") || path.contains("shovel")
            || path.contains("hoe")) return Category.EQUIPMENT;
        if (path.contains("ore") || path.contains("raw_") || path.contains("ingot")
            || path.contains("nugget") || path.contains("diamond") || path.contains("emerald")
            || path.contains("lapis") || path.contains("coal") || path.contains("redstone")) return Category.MINERALS;
        if (path.contains("bread") || path.contains("beef") || path.contains("pork") || path.contains("chicken")
            || path.contains("carrot") || path.contains("potato") || path.contains("apple")
            || path.contains("stew") || path.contains("fish") || path.contains("melon")) return Category.FOOD;
        if (path.contains("seed") || path.contains("sapling") || path.contains("flower")
            || path.contains("wheat") || path.contains("leaves") || path.contains("crop")) return Category.PLANTS;
        if (path.contains("bone") || path.contains("string") || path.contains("rotten_flesh")
            || path.contains("gunpowder") || path.contains("spider_eye") || path.contains("slime")) return Category.MOB_DROPS;
        if (stack.getItem().getDefaultStack().isFood()) return Category.FOOD;
        return Category.BLOCKS_MISC;
    }

    private static String itemId(ItemStack stack) {
        return Registries.ITEM.getId(stack.getItem()).toString();
    }

    private enum Category { ENDER, EQUIPMENT, MINERALS, FOOD, PLANTS, MOB_DROPS, BLOCKS_MISC }
    private record ContainerRef(BlockPos pos, Inventory inventory) {}
    private record ScanSnapshot(List<ContainerRef> containers, Map<String, Integer> itemCounts, int slots, long worldTime) {}
}
