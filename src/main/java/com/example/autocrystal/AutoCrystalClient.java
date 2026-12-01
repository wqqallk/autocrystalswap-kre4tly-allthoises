package com.example.autocrystal;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.network.ClientPlayerInteractionManager;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.decoration.EndCrystalEntity;
import net.minecraft.item.Items;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

public class AutoCrystalClient implements ClientModInitializer {

    /** Случайная задержка перед каждым действием (постановка и взрыв), мс. */
    private static final int MIN_DELAY_MS = 60;
    private static final int MAX_DELAY_MS = 120;

    /** Как часто перепроверяем, если обсидиан/кристалл ещё не появились, мс. */
    private static final int POLL_MS = 10;
    /** Сколько максимум ждём каждый этап, мс. */
    private static final int TIMEOUT_MS = 1500;

    private static final ScheduledExecutorService TIMER =
            Executors.newSingleThreadScheduledExecutor(task -> {
                Thread thread = new Thread(task, "autocrystal-timer");
                thread.setDaemon(true);
                return thread;
            });

    // Всё ниже читается и меняется только в главном потоке клиента
    private static boolean enabled = false;
    private static boolean busy = false;
    private static int session = 0;
    private static long stageStartedAt = 0;
    private static BlockPos targetPos = null;
    private static int previousSlot = -1;

    @Override
    public void onInitializeClient() {
        // /autocrystal — включить / выключить
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                dispatcher.register(ClientCommandManager.literal("autocrystal").executes(context -> {
                    enabled = !enabled;
                    if (!enabled) {
                        reset(MinecraftClient.getInstance());
                    }
                    context.getSource().sendFeedback(
                            Text.literal("AutoCrystal: " + (enabled ? "ON" : "OFF")));
                    return 1;
                })));

        // Ловим установку обсидиана
        UseBlockCallback.EVENT.register((player, world, hand, hitResult) -> {
            if (enabled
                    && !busy
                    && world.isClient()
                    && player.getStackInHand(hand).isOf(Items.OBSIDIAN)) {
                BlockPos clicked = hitResult.getBlockPos();
                targetPos = world.getBlockState(clicked).isReplaceable()
                        ? clicked
                        : clicked.offset(hitResult.getSide());

                MinecraftClient client = MinecraftClient.getInstance();
                busy = true;
                int id = ++session;
                stageStartedAt = System.currentTimeMillis();
                later(client, randomDelay(), () -> placeCrystal(client, id));
            }
            return ActionResult.PASS;
        });
    }

    /** Этап 1: ставим кристалл на обсидиан. */
    private static void placeCrystal(MinecraftClient client, int id) {
        if (!busy || id != session) {
            return;
        }

        ClientPlayerEntity player = client.player;
        ClientWorld world = client.world;
        ClientPlayerInteractionManager manager = client.interactionManager;
        if (!enabled || player == null || world == null || manager == null) {
            reset(client);
            return;
        }
        if (System.currentTimeMillis() - stageStartedAt > TIMEOUT_MS) {
            reset(client);
            return;
        }

        // Обсидиан ещё не появился — проверим чуть позже
        if (!world.getBlockState(targetPos).isOf(Blocks.OBSIDIAN)) {
            later(client, POLL_MS, () -> placeCrystal(client, id));
            return;
        }

        int slot = findCrystalSlot(player);
        if (slot == -1) {
            reset(client);
            return;
        }

        previousSlot = player.getInventory().getSelectedSlot();
        player.getInventory().setSelectedSlot(slot);

        Vec3d hitPos = new Vec3d(
                targetPos.getX() + 0.5,
                targetPos.getY() + 1.0,
                targetPos.getZ() + 0.5);
        BlockHitResult hit = new BlockHitResult(hitPos, Direction.UP, targetPos, false);

        ActionResult result = manager.interactBlock(player, Hand.MAIN_HAND, hit);
        if (result.isAccepted()) {
            player.swingHand(Hand.MAIN_HAND);
            stageStartedAt = System.currentTimeMillis();
            later(client, randomDelay(), () -> explodeCrystal(client, id));
        } else {
            reset(client);
        }
    }

    /** Этап 2: бьём по кристаллу, он взрывается. */
    private static void explodeCrystal(MinecraftClient client, int id) {
        if (!busy || id != session) {
            return;
        }

        ClientPlayerEntity player = client.player;
        ClientWorld world = client.world;
        ClientPlayerInteractionManager manager = client.interactionManager;
        if (!enabled || player == null || world == null || manager == null) {
            reset(client);
            return;
        }
        if (System.currentTimeMillis() - stageStartedAt > TIMEOUT_MS) {
            reset(client);
            return;
        }

        List<EndCrystalEntity> crystals = world.getEntitiesByClass(
                EndCrystalEntity.class, new Box(targetPos.up()), crystal -> true);

        // Кристалл ещё не пришёл с сервера — проверим чуть позже
        if (crystals.isEmpty()) {
            later(client, POLL_MS, () -> explodeCrystal(client, id));
            return;
        }

        manager.attackEntity(player, crystals.get(0));
        player.swingHand(Hand.MAIN_HAND);
        reset(client);
    }

    private static int randomDelay() {
        return ThreadLocalRandom.current().nextInt(MIN_DELAY_MS, MAX_DELAY_MS + 1);
    }

    /** Запускает задачу в главном потоке клиента через delayMs миллисекунд. */
    private static void later(MinecraftClient client, long delayMs, Runnable task) {
        TIMER.schedule(() -> client.execute(task), delayMs, TimeUnit.MILLISECONDS);
    }

    private static int findCrystalSlot(ClientPlayerEntity player) {
        for (int i = 0; i < 9; i++) {
            if (player.getInventory().getStack(i).isOf(Items.END_CRYSTAL)) {
                return i;
            }
        }
        return -1;
    }

    private static void reset(MinecraftClient client) {
        if (previousSlot != -1 && client.player != null) {
            client.player.getInventory().setSelectedSlot(previousSlot);
        }
        previousSlot = -1;
        busy = false;
        targetPos = null;
        session++;
    }
}
